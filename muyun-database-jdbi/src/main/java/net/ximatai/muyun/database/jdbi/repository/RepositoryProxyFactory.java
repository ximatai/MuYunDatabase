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
import java.util.stream.Collectors;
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
                    m -> entityDaoDelegate == null ? EntityDaoMethodType.NONE : EntityDaoMethodType.resolve(m)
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
            EntityDaoMethodType type = entityDaoDelegate == null ? EntityDaoMethodType.NONE : EntityDaoMethodType.resolve(method);
            entityDaoMethodTypes.put(method, type);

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
        NONE(null),
        ENSURE_TABLE("ensureTable", legacy(boolean.class)),
        INSERT("insert", legacy(Object.class, Object.class)),
        UPDATE_BY_ID("updateById", legacy(int.class, Object.class)),
        UPDATE_BY_ID_AND_CONDITION("updateByIdAndCondition", legacy(int.class, Object.class, Map.class)),
        DELETE_BY_ID("deleteById", legacy(int.class, Object.class)),
        DELETE_BY_ID_AND_CONDITION("deleteByIdAndCondition", legacy(int.class, Object.class, Map.class)),
        EXISTS_BY_ID("existsById", legacy(boolean.class, Object.class)),
        FIND_BY_ID("findById", legacy(Object.class, Object.class)),
        QUERY("query", legacy(List.class, Criteria.class, PageRequest.class, Sort[].class)),
        LIST("list", legacy(List.class, Criteria.class, Sort[].class), legacy(List.class, Criteria.class, PageRequest.class, Sort[].class)),
        PAGE_QUERY("pageQuery", legacy(PageResult.class, Criteria.class, PageRequest.class, Sort[].class)),
        PAGE("page", legacy(PageResult.class, Criteria.class, PageRequest.class, Sort[].class)),
        COUNT("count", legacy(long.class, Criteria.class)),
        UPSERT("upsert", legacy(int.class, Object.class)),
        INSERT_BATCH("insertBatch", exact(BatchWriteResult.class, List.class, int.class)),
        UPDATE_BY_ID_BATCH("updateByIdBatch", exact(BatchWriteResult.class, List.class, int.class)),
        UPSERT_BATCH("upsertBatch", exact(BatchWriteResult.class, List.class, int.class)),
        QUERY_FIELDS("queryFields", exact(List.class, List.class, Criteria.class, PageRequest.class, Sort[].class)),
        SEEK("seek", exact(CursorPage.class, Criteria.class, int.class, SeekCursor.class, Sort[].class)),
        SEEK_FIELDS("seekFields", exact(CursorPage.class, List.class, Criteria.class, int.class, SeekCursor.class, Sort[].class)),
        FIND_BY_KEYS("findByKeys", exact(Map.class, String.class, Collection.class, Criteria.class, int.class)),
        FIND_FIELDS_BY_KEYS("findFieldsByKeys", exact(Map.class, String.class, Collection.class, List.class, Criteria.class, int.class)),
        GROUP_BY_KEYS("groupByKeys", exact(Map.class, String.class, Collection.class, Criteria.class, int.class)),
        GROUP_FIELDS_BY_KEYS("groupFieldsByKeys", exact(Map.class, String.class, Collection.class, List.class, Criteria.class, int.class)),
        AGGREGATE_RESULT("aggregateResult", exact(AggregateResult.class, Criteria.class, AggregateQuery.class)),
        PAGE_AGGREGATE("pageAggregate", exact(PageResult.class, Criteria.class, AggregateQuery.class, PageRequest.class));

        private static final Map<String, EntityDaoMethodType> BY_NAME = Arrays.stream(values())
                .filter(type -> type != NONE)
                .collect(Collectors.toUnmodifiableMap(type -> type.methodName, type -> type));

        private final String methodName;
        private final DaoSignature[] signatures;

        EntityDaoMethodType(String methodName, DaoSignature... signatures) {
            this.methodName = methodName;
            this.signatures = signatures;
        }

        static EntityDaoMethodType resolve(Method method) {
            var type = BY_NAME.get(method.getName());
            if (type == null) {
                return NONE;
            }
            Class<?>[] parameters = method.getParameterTypes();
            boolean reservedParameters = false;
            for (DaoSignature signature : type.signatures) {
                if (signature.matchesParameters(parameters)) {
                    reservedParameters = true;
                    if (signature.matchesReturnType(method.getReturnType())) {
                        return type;
                    }
                }
            }
            if (!reservedParameters && (method.isDefault() || hasJdbiSqlAnnotation(method))) {
                return NONE;
            }
            String expected = Arrays.stream(type.signatures)
                    .map(signature -> signature.description(type.methodName))
                    .collect(Collectors.joining(" or "));
            throw new IllegalStateException("Invalid EntityDao reserved method signature for '" + method.getName()
                    + "': " + method + ". Expected signature: " + expected);
        }
    }

    @SuppressWarnings("unchecked")
    private final class EntityDaoDelegate {
        private final Class<?> entityType;

        private EntityDaoDelegate(Class<?> entityType) {
            this.entityType = entityType;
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

    private static DaoSignature exact(Class<?> returns, Class<?>... parameters) {
        return new DaoSignature(false, returns, parameters);
    }

    private static DaoSignature legacy(Class<?> returns, Class<?>... parameters) {
        return new DaoSignature(true, returns, parameters);
    }

    private record DaoSignature(boolean legacy, Class<?> returns, Class<?>... parameters) {
        boolean matchesParameters(Class<?>[] actual) {
            if (!legacy) {
                return Arrays.equals(parameters, actual);
            }
            // Original CRUD APIs accept specialized entity/ID arguments, covariant results,
            // boxed counts and overloads that omit the trailing sort varargs.
            boolean omittedSort = parameters.length == actual.length + 1 && parameters[actual.length] == Sort[].class;
            if (actual.length != parameters.length && !omittedSort) {
                return false;
            }
            for (int i = 0; i < actual.length; i++) {
                if (parameters[i] != Object.class && parameters[i] != actual[i]
                        && !(parameters[i] == Map.class && Map.class.isAssignableFrom(actual[i]))) {
                    return false;
                }
            }
            return true;
        }

        boolean matchesReturnType(Class<?> result) {
            if (!legacy) {
                return returns == result;
            }
            if (returns == Object.class) {
                return result != void.class && result != Void.class;
            }
            return returns.isAssignableFrom(result) || returns == int.class && result == Integer.class
                    || returns == long.class && result == Long.class || returns == boolean.class && result == Boolean.class;
        }

        String description(String name) {
            return returns.getSimpleName() + " " + name + "(" + Arrays.stream(parameters)
                    .map(Class::getSimpleName).collect(Collectors.joining(", ")) + ")";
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
