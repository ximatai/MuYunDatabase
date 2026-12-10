package net.ximatai.muyun.database.jdbi.repository;

import net.ximatai.muyun.database.core.orm.AggregateQuery;
import net.ximatai.muyun.database.core.orm.AggregateResult;
import net.ximatai.muyun.database.core.orm.BatchWriteResult;
import net.ximatai.muyun.database.core.orm.Criteria;
import net.ximatai.muyun.database.core.orm.CursorPage;
import net.ximatai.muyun.database.core.orm.SeekCursor;
import net.ximatai.muyun.database.jdbi.JdbiWrites;
import org.jdbi.v3.core.Handle;
import net.ximatai.muyun.database.core.orm.EntityDao;
import net.ximatai.muyun.database.core.orm.PageRequest;
import net.ximatai.muyun.database.core.orm.PageResult;
import net.ximatai.muyun.database.core.orm.SimpleEntityManager;
import net.ximatai.muyun.database.core.orm.Sort;
import net.ximatai.muyun.database.jdbi.repository.EntityDaoTypeResolver.EntityDaoTypes;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.mapper.reflect.BeanMapper;
import org.jdbi.v3.core.result.ResultIterable;
import org.jdbi.v3.sqlobject.statement.SqlBatch;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.BaseStream;

/** Shared repository validation and dispatch. Frameworks own discovery and bean lifecycle. */
public final class RepositoryProxyFactory {

    private final Class<? extends Annotation> repositoryAnnotation;
    private final Jdbi jdbi;
    private final SimpleEntityManager entityManager;

    public RepositoryProxyFactory(Class<? extends Annotation> repositoryAnnotation, Jdbi jdbi,
                                  SimpleEntityManager entityManager) {
        this.repositoryAnnotation = Objects.requireNonNull(repositoryAnnotation, "repositoryAnnotation");
        this.jdbi = jdbi;
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager");
    }

    @SuppressWarnings("unchecked")
    public <T> T create(Class<T> daoType) {
        Objects.requireNonNull(daoType, "daoType");
        if (!daoType.isInterface()) {
            throw new IllegalArgumentException("MuYun repository must be an interface: " + daoType.getName());
        }
        InvocationHandler handler = new DaoInvocationHandler(daoType);
        return (T) Proxy.newProxyInstance(
                daoType.getClassLoader(),
                new Class<?>[]{daoType},
                handler
        );
    }

    private final class DaoInvocationHandler implements InvocationHandler {

        private final Class<?> daoType;
        private final Map<Method, EntityDaoMethodType> entityDaoMethodTypes = new ConcurrentHashMap<>();
        private final EntityDaoDelegate entityDaoDelegate;

        private DaoInvocationHandler(Class<?> daoType) {
            this.daoType = daoType;
            this.entityDaoDelegate = resolveEntityDaoDelegate(daoType);

            if (!daoType.isAnnotationPresent(repositoryAnnotation)) {
                throw new IllegalStateException("DAO interface must be annotated with @MuYunRepository: " + daoType.getName());
            }

            for (Method method : daoType.getMethods()) {
                if (method.getDeclaringClass() == Object.class || Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                validateMethod(method);
            }
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Object[] safeArgs = args == null ? new Object[0] : args;

            if (method.getDeclaringClass() == Object.class) {
                return method.invoke(this, safeArgs);
            }
            EntityDaoMethodType type = entityDaoMethodTypes.computeIfAbsent(
                    method,
                    m -> entityDaoDelegate == null ? EntityDaoMethodType.NONE : entityDaoDelegate.resolve(m)
            );
            if (type != EntityDaoMethodType.NONE) {
                return entityDaoDelegate.invoke(type, safeArgs);
            }
            if (method.isDefault()) {
                return invokeDefault(proxy, method, safeArgs);
            }
            return invokeViaJdbi(method, safeArgs);
        }

        private void validateMethod(Method method) {
            EntityDaoMethodType type = entityDaoDelegate == null ? EntityDaoMethodType.NONE : entityDaoDelegate.resolve(method);
            entityDaoMethodTypes.put(method, type);
            if (entityDaoDelegate != null) {
                entityDaoDelegate.validate(method, type);
            }

            if (type != EntityDaoMethodType.NONE) {
                if (hasJdbiSqlAnnotation(method)) {
                    throw new IllegalStateException("CRUD method is reserved by EntityDao and must not use SQL annotations: " + method);
                }
                return;
            }

            if (method.isDefault()) {
                return;
            }

            if (!hasJdbiSqlAnnotation(method)) {
                if (entityDaoDelegate != null) {
                    throw new IllegalStateException("Non-CRUD method must use Jdbi SQL annotations: " + method);
                }
                throw new IllegalStateException("Method must use Jdbi SQL annotations: " + method);
            }

            if (jdbi == null) {
                throw new IllegalStateException("Jdbi SQL Object annotations require Jdbi bean: " + method);
            }
            Class<?> result = method.getReturnType();
            if (method.isAnnotationPresent(SqlBatch.class)
                    && (Iterator.class.isAssignableFrom(result) || BaseStream.class.isAssignableFrom(result)
                    || ResultIterable.class.isAssignableFrom(result))) {
                throw new IllegalStateException("Repository @SqlBatch must return a materialized result: " + method);
            }
        }

        private Object invokeViaJdbi(Method method, Object[] args) throws Throwable {
            SqlBatch batch = method.getAnnotation(SqlBatch.class);
            if (batch != null) {
                return JdbiWrites.execute(jdbi, batch.transactional(), false,
                        handle -> invokeAttached(handle, method, args));
            }
            try {
                if (entityDaoDelegate != null) {
                    return jdbi.withHandle(handle -> invokeAttached(handle, method, args));
                }
                return jdbi.withExtension(daoType, extension -> invokeSqlMethod(method, extension, args));
            } catch (RuntimeException ex) {
                Throwable cause = ex.getCause();
                if (cause != null && !(cause instanceof RuntimeException)) {
                    throw cause;
                }
                throw ex;
            }
        }

        private Object invokeAttached(Handle handle, Method method, Object[] args) {
            if (entityDaoDelegate != null) {
                handle.registerRowMapper(BeanMapper.factory(entityDaoDelegate.entityType()));
            }
            return invokeSqlMethod(method, handle.attach(daoType), args);
        }

        private Object invokeSqlMethod(Method method, Object extension, Object[] args) {
            try {
                if (!method.canAccess(extension)) {
                    method.trySetAccessible();
                }
                return method.invoke(extension, args);
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new RuntimeException(cause);
            } catch (IllegalAccessException ex) {
                throw new RuntimeException(ex);
            }
        }

        private EntityDaoDelegate resolveEntityDaoDelegate(Class<?> type) {
            EntityDaoTypes daoTypes = resolveEntityDaoTypes(type);
            if (daoTypes == null) {
                return null;
            }
            if (!type.isAnnotationPresent(repositoryAnnotation)) {
                throw new IllegalStateException("EntityDao interface must use @MuYunRepository: " + type.getName());
            }
            return new EntityDaoDelegate(daoTypes.entityType());
        }
    }

    private EntityDaoTypes resolveEntityDaoTypes(Class<?> daoType) {
        return EntityDaoTypeResolver.resolve(daoType);
    }

    private static Object invokeDefault(Object proxy, Method method, Object[] args) throws Throwable {
        Class<?> declaringClass = method.getDeclaringClass();
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(declaringClass, MethodHandles.lookup());
        return lookup
                .findSpecial(
                        declaringClass,
                        method.getName(),
                        MethodType.methodType(method.getReturnType(), method.getParameterTypes()),
                        declaringClass
                )
                .bindTo(proxy)
                .invokeWithArguments(args);
    }

    private static boolean hasJdbiSqlAnnotation(Method method) {
        return method.isAnnotationPresent(SqlQuery.class)
                || method.isAnnotationPresent(SqlUpdate.class)
                || method.isAnnotationPresent(SqlBatch.class);
    }

    private enum EntityDaoMethodType {
        NONE,
        ENSURE_TABLE,
        INSERT,
        UPDATE_BY_ID,
        UPDATE_BY_ID_AND_CONDITION,
        DELETE_BY_ID,
        DELETE_BY_ID_AND_CONDITION,
        EXISTS_BY_ID,
        FIND_BY_ID,
        QUERY,
        LIST,
        PAGE_QUERY,
        PAGE,
        COUNT,
        UPSERT,
        INSERT_BATCH,
        UPDATE_BY_ID_BATCH,
        UPSERT_BATCH,
        QUERY_FIELDS,
        SEEK,
        SEEK_FIELDS,
        FIND_BY_KEYS,
        FIND_FIELDS_BY_KEYS,
        GROUP_BY_KEYS,
        GROUP_FIELDS_BY_KEYS,
        AGGREGATE_RESULT,
        PAGE_AGGREGATE
    }

    @SuppressWarnings("unchecked")
    private final class EntityDaoDelegate {
        private static final Set<String> RESERVED_METHOD_NAMES = Set.of(
                "ensureTable",
                "insert",
                "updateById",
                "updateByIdAndCondition",
                "deleteById",
                "deleteByIdAndCondition",
                "existsById",
                "findById",
                "query",
                "list",
                "pageQuery",
                "page",
                "count",
                "upsert"
        );

        private static final Map<String, DaoSignature> ADDITIONAL_SIGNATURES = Map.ofEntries(
                Map.entry("insertBatch", new DaoSignature(EntityDaoMethodType.INSERT_BATCH, BatchWriteResult.class, List.class, int.class)),
                Map.entry("updateByIdBatch", new DaoSignature(EntityDaoMethodType.UPDATE_BY_ID_BATCH, BatchWriteResult.class, List.class, int.class)),
                Map.entry("upsertBatch", new DaoSignature(EntityDaoMethodType.UPSERT_BATCH, BatchWriteResult.class, List.class, int.class)),
                Map.entry("queryFields", new DaoSignature(EntityDaoMethodType.QUERY_FIELDS, List.class, List.class, Criteria.class, PageRequest.class, Sort[].class)),
                Map.entry("seek", new DaoSignature(EntityDaoMethodType.SEEK, CursorPage.class, Criteria.class, int.class, SeekCursor.class, Sort[].class)),
                Map.entry("seekFields", new DaoSignature(EntityDaoMethodType.SEEK_FIELDS, CursorPage.class, List.class, Criteria.class, int.class, SeekCursor.class, Sort[].class)),
                Map.entry("findByKeys", new DaoSignature(EntityDaoMethodType.FIND_BY_KEYS, Map.class, String.class, Collection.class, Criteria.class, int.class)),
                Map.entry("findFieldsByKeys", new DaoSignature(EntityDaoMethodType.FIND_FIELDS_BY_KEYS, Map.class, String.class, Collection.class, List.class, Criteria.class, int.class)),
                Map.entry("groupByKeys", new DaoSignature(EntityDaoMethodType.GROUP_BY_KEYS, Map.class, String.class, Collection.class, Criteria.class, int.class)),
                Map.entry("groupFieldsByKeys", new DaoSignature(EntityDaoMethodType.GROUP_FIELDS_BY_KEYS, Map.class, String.class, Collection.class, List.class, Criteria.class, int.class)),
                Map.entry("aggregateResult", new DaoSignature(EntityDaoMethodType.AGGREGATE_RESULT, AggregateResult.class, Criteria.class, AggregateQuery.class)),
                Map.entry("pageAggregate", new DaoSignature(EntityDaoMethodType.PAGE_AGGREGATE, PageResult.class, Criteria.class, AggregateQuery.class, PageRequest.class))
        );

        private final Class<?> entityType;

        private EntityDaoDelegate(Class<?> entityType) {
            this.entityType = entityType;
        }

        private EntityDaoMethodType resolve(Method method) {
            String name = method.getName();
            Class<?>[] paramTypes = method.getParameterTypes();
            Class<?> returnType = method.getReturnType();

            DaoSignature additional = ADDITIONAL_SIGNATURES.get(name);
            if (additional != null) {
                return additional.matches(method) ? additional.type() : EntityDaoMethodType.NONE;
            }

            if ("ensureTable".equals(name) && paramTypes.length == 0 && isBooleanReturn(returnType)) {
                return EntityDaoMethodType.ENSURE_TABLE;
            }
            if ("insert".equals(name)
                    && paramTypes.length == 1
                    && returnType != void.class
                    && returnType != Void.class) {
                return EntityDaoMethodType.INSERT;
            }
            if ("updateById".equals(name) && paramTypes.length == 1 && isIntReturn(returnType)) {
                return EntityDaoMethodType.UPDATE_BY_ID;
            }
            if ("updateByIdAndCondition".equals(name)
                    && paramTypes.length == 2
                    && Map.class.isAssignableFrom(paramTypes[1])
                    && isIntReturn(returnType)) {
                return EntityDaoMethodType.UPDATE_BY_ID_AND_CONDITION;
            }
            if ("deleteById".equals(name) && paramTypes.length == 1 && isIntReturn(returnType)) {
                return EntityDaoMethodType.DELETE_BY_ID;
            }
            if ("deleteByIdAndCondition".equals(name)
                    && paramTypes.length == 2
                    && Map.class.isAssignableFrom(paramTypes[1])
                    && isIntReturn(returnType)) {
                return EntityDaoMethodType.DELETE_BY_ID_AND_CONDITION;
            }
            if ("existsById".equals(name) && paramTypes.length == 1 && isBooleanReturn(returnType)) {
                return EntityDaoMethodType.EXISTS_BY_ID;
            }
            if ("findById".equals(name)
                    && paramTypes.length == 1
                    && returnType != void.class
                    && returnType != Void.class) {
                return EntityDaoMethodType.FIND_BY_ID;
            }
            if ("query".equals(name)
                    && (paramTypes.length == 2 || (paramTypes.length == 3 && paramTypes[2] == Sort[].class))
                    && paramTypes[0] == Criteria.class
                    && paramTypes[1] == PageRequest.class
                    && java.util.List.class.isAssignableFrom(returnType)) {
                return EntityDaoMethodType.QUERY;
            }
            if ("list".equals(name)
                    && (paramTypes.length == 1
                    || (paramTypes.length == 2 && (paramTypes[1] == PageRequest.class || paramTypes[1] == Sort[].class))
                    || (paramTypes.length == 3 && paramTypes[1] == PageRequest.class && paramTypes[2] == Sort[].class))
                    && paramTypes[0] == Criteria.class
                    && java.util.List.class.isAssignableFrom(returnType)) {
                return EntityDaoMethodType.LIST;
            }
            if ("pageQuery".equals(name)
                    && (paramTypes.length == 2 || (paramTypes.length == 3 && paramTypes[2] == Sort[].class))
                    && paramTypes[0] == Criteria.class
                    && paramTypes[1] == PageRequest.class
                    && PageResult.class.isAssignableFrom(returnType)) {
                return EntityDaoMethodType.PAGE_QUERY;
            }
            if ("page".equals(name)
                    && (paramTypes.length == 2 || (paramTypes.length == 3 && paramTypes[2] == Sort[].class))
                    && paramTypes[0] == Criteria.class
                    && paramTypes[1] == PageRequest.class
                    && PageResult.class.isAssignableFrom(returnType)) {
                return EntityDaoMethodType.PAGE;
            }
            if ("upsert".equals(name) && paramTypes.length == 1 && isIntReturn(returnType)) {
                return EntityDaoMethodType.UPSERT;
            }
            if ("count".equals(name)
                    && paramTypes.length == 1
                    && paramTypes[0] == Criteria.class
                    && isLongReturn(returnType)) {
                return EntityDaoMethodType.COUNT;
            }
            return EntityDaoMethodType.NONE;
        }

        private void validate(Method method, EntityDaoMethodType resolvedType) {
            if (!RESERVED_METHOD_NAMES.contains(method.getName()) && !ADDITIONAL_SIGNATURES.containsKey(method.getName())) {
                return;
            }
            if (resolvedType != EntityDaoMethodType.NONE) {
                return;
            }
            throw new IllegalStateException(
                    "Invalid EntityDao reserved method signature for '" + method.getName()
                            + "': " + method
                            + ". Expected signature: " + expectedSignature(method.getName())
            );
        }

        private boolean isIntReturn(Class<?> returnType) {
            return returnType == int.class || returnType == Integer.class;
        }

        private boolean isLongReturn(Class<?> returnType) {
            return returnType == long.class || returnType == Long.class;
        }

        private boolean isBooleanReturn(Class<?> returnType) {
            return returnType == boolean.class || returnType == Boolean.class;
        }

        private String expectedSignature(String name) {
            DaoSignature additional = ADDITIONAL_SIGNATURES.get(name);
            if (additional != null) {
                return additional.description(name);
            }
            return switch (name) {
                case "ensureTable" -> "boolean ensureTable()";
                case "insert" -> "ID insert(T entity)";
                case "updateById" -> "int updateById(T entity)";
                case "updateByIdAndCondition" -> "int updateByIdAndCondition(T entity, Map<String, Object> conditions)";
                case "deleteById" -> "int deleteById(ID id)";
                case "deleteByIdAndCondition" -> "int deleteByIdAndCondition(ID id, Map<String, Object> conditions)";
                case "existsById" -> "boolean existsById(ID id)";
                case "findById" -> "T findById(ID id)";
                case "query" -> "List<T> query(Criteria criteria, PageRequest pageRequest, Sort... sorts)";
                case "list" -> "List<T> list(Criteria criteria, Sort... sorts)";
                case "pageQuery" -> "PageResult<T> pageQuery(Criteria criteria, PageRequest pageRequest, Sort... sorts)";
                case "page" -> "PageResult<T> page(Criteria criteria, PageRequest pageRequest, Sort... sorts)";
                case "count" -> "long count(Criteria criteria)";
                case "upsert" -> "int upsert(T entity)";
                default -> "see EntityDao<T, ID>";
            };
        }

        private Class<?> entityType() {
            return entityType;
        }

        private Object invoke(EntityDaoMethodType type, Object[] args) {
            Class<Object> entityClass = (Class<Object>) entityType;
            return switch (type) {
                case ENSURE_TABLE -> entityManager.ensureTable((Class<Object>) entityType);
                case INSERT -> entityManager.insert(args[0]);
                case UPDATE_BY_ID -> entityManager.update(args[0]);
                case UPDATE_BY_ID_AND_CONDITION -> entityManager.update(args[0], castMap(args[1]));
                case DELETE_BY_ID -> entityManager.deleteById((Class<Object>) entityType, args[0]);
                case DELETE_BY_ID_AND_CONDITION -> entityManager.deleteById((Class<Object>) entityType, args[0], castMap(args[1]));
                case EXISTS_BY_ID -> entityManager.exists((Class<Object>) entityType, args[0]);
                case FIND_BY_ID -> entityManager.findById((Class<Object>) entityType, args[0]);
                case QUERY -> entityManager.query((Class<Object>) entityType, (Criteria) args[0], (PageRequest) args[1], extractSorts(args, 2));
                case LIST -> {
                    if (args != null && args.length > 1 && args[1] instanceof PageRequest pageRequest) {
                        yield entityManager.query((Class<Object>) entityType, (Criteria) args[0], pageRequest, extractSorts(args, 2));
                    }
                    yield entityManager.list((Class<Object>) entityType, (Criteria) args[0], extractSorts(args, 1));
                }
                case PAGE_QUERY -> entityManager.pageQuery((Class<Object>) entityType, (Criteria) args[0], (PageRequest) args[1], extractSorts(args, 2));
                case PAGE -> entityManager.pageQuery((Class<Object>) entityType, (Criteria) args[0], (PageRequest) args[1], extractSorts(args, 2));
                case COUNT -> entityManager.count((Class<Object>) entityType, (Criteria) args[0]);
                case UPSERT -> entityManager.upsert(args[0]);
                case INSERT_BATCH -> entityManager.insertBatch(entityClass, (List<?>) args[0], (int) args[1]);
                case UPDATE_BY_ID_BATCH -> entityManager.updateByIdBatch(entityClass, (List<?>) args[0], (int) args[1]);
                case UPSERT_BATCH -> entityManager.upsertBatch(entityClass, (List<?>) args[0], (int) args[1]);
                case QUERY_FIELDS -> entityManager.queryFields(entityClass, (List<String>) args[0], (Criteria) args[1], (PageRequest) args[2], extractSorts(args, 3));
                case SEEK -> entityManager.seek(entityClass, (Criteria) args[0], (int) args[1], (SeekCursor) args[2], extractSorts(args, 3));
                case SEEK_FIELDS -> entityManager.seekFields(entityClass, (List<String>) args[0], (Criteria) args[1], (int) args[2], (SeekCursor) args[3], extractSorts(args, 4));
                case FIND_BY_KEYS -> entityManager.findByKeys(entityClass, (String) args[0], (Collection<?>) args[1], (Criteria) args[2], (int) args[3]);
                case FIND_FIELDS_BY_KEYS -> entityManager.findFieldsByKeys(entityClass, (String) args[0], (Collection<?>) args[1], (List<String>) args[2], (Criteria) args[3], (int) args[4]);
                case GROUP_BY_KEYS -> entityManager.groupByKeys(entityClass, (String) args[0], (Collection<?>) args[1], (Criteria) args[2], (int) args[3]);
                case GROUP_FIELDS_BY_KEYS -> entityManager.groupFieldsByKeys(entityClass, (String) args[0], (Collection<?>) args[1], (List<String>) args[2], (Criteria) args[3], (int) args[4]);
                case AGGREGATE_RESULT -> entityManager.aggregateResult(entityClass, (Criteria) args[0], (AggregateQuery) args[1]);
                case PAGE_AGGREGATE -> entityManager.pageAggregate(entityClass, (Criteria) args[0], (AggregateQuery) args[1], (PageRequest) args[2]);
                case NONE -> throw new IllegalStateException("Unexpected EntityDao method type");
            };
        }
    }

    private record DaoSignature(EntityDaoMethodType type, Class<?> returns, Class<?>... parameters) {
        boolean matches(Method method) {
            return returns == method.getReturnType() && Arrays.equals(parameters, method.getParameterTypes());
        }

        String description(String name) {
            return returns.getSimpleName() + " " + name + "(" + Arrays.stream(parameters)
                    .map(Class::getSimpleName).collect(java.util.stream.Collectors.joining(", ")) + ")";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }

    private static Sort[] extractSorts(Object[] args, int index) {
        if (args == null || args.length <= index || args[index] == null) {
            return new Sort[0];
        }
        if (args[index] instanceof Sort[] sorts) {
            return sorts;
        }
        if (args[index] instanceof Sort sort) {
            return new Sort[]{sort};
        }
        throw new IllegalArgumentException("Sort arguments must be Sort[]");
    }
}
