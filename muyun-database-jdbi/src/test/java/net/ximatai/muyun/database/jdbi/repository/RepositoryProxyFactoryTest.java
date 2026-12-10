package net.ximatai.muyun.database.jdbi.repository;

import net.ximatai.muyun.database.core.orm.BatchWriteResult;
import net.ximatai.muyun.database.core.orm.Criteria;
import net.ximatai.muyun.database.core.orm.EntityDao;
import net.ximatai.muyun.database.core.orm.PageRequest;
import net.ximatai.muyun.database.core.orm.SimpleEntityManager;
import net.ximatai.muyun.database.core.orm.Sort;
import org.jdbi.v3.sqlobject.statement.SqlBatch;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoryProxyFactoryTest {
    @Test
    void sharedProxyDispatchesReadAndWriteMethodsWithMappedEntityType() {
        List<String> calls = new ArrayList<>();
        SimpleEntityManager manager = manager((proxy, method, args) -> {
            assertSame(DemoRole.class, args[0]);
            calls.add(method.getName());
            return null;
        });
        PureEntityDao repository = new RepositoryProxyFactory(Repository.class, null, manager).create(PureEntityDao.class);
        Criteria criteria = Criteria.of();
        List<String> keys = List.of("key");
        List<String> fields = List.of("id");

        repository.insertBatch(List.of(), 2);
        repository.updateByIdBatch(List.of(), 2);
        repository.upsertBatch(List.of(), 2);
        repository.queryFields(fields, criteria, null);
        repository.seek(criteria, 2, null);
        repository.seekFields(fields, criteria, 2, null);
        repository.findByKeys("id", keys, criteria, 2);
        repository.findFieldsByKeys("id", keys, fields, criteria, 2);
        repository.groupByKeys("id", keys, criteria, 2);
        repository.groupFieldsByKeys("id", keys, fields, criteria, 2);
        repository.aggregateResult(criteria, null);
        repository.pageAggregate(criteria, null, null);

        assertEquals(List.of("insertBatch", "updateByIdBatch", "upsertBatch", "queryFields", "seek", "seekFields",
                "findByKeys", "findFieldsByKeys", "groupByKeys", "groupFieldsByKeys", "aggregateResult",
                "pageAggregate"), calls);
    }

    @Test
    void sharedValidationRejectsSqlBatchOnReservedMethod() {
        var factory = new RepositoryProxyFactory(Repository.class, null, manager((proxy, method, args) -> null));
        var failure = assertThrows(IllegalStateException.class, () -> factory.create(InvalidBatchRepository.class));
        assertTrue(failure.getMessage().startsWith("CRUD method is reserved by EntityDao and must not use SQL annotations:"));
    }

    @Test
    void changingOnlyTheProjectionReturnTypeDoesNotCreateACustomOverload() {
        var factory = new RepositoryProxyFactory(Repository.class, null, manager((proxy, method, args) -> null));
        var failure = assertThrows(IllegalStateException.class, () -> factory.create(InvalidProjectionDao.class));
        assertTrue(failure.getMessage().contains("Invalid EntityDao reserved method signature for 'queryFields'"));
    }

    @Repository
    interface InvalidProjectionDao extends PureEntityDao {
        @Override
        default ArrayList<Map<String, Object>> queryFields(List<String> fields, Criteria criteria,
                                                           PageRequest page, Sort... sorts) {
            return new ArrayList<>();
        }
    }

    @Repository
    interface InvalidBatchRepository extends EntityDao<DemoRole, String> {
        @Override
        @SqlBatch("delete from sample_role")
        BatchWriteResult<String> updateByIdBatch(List<? extends DemoRole> rows, int chunkSize);
    }

    @Test
    void acceptsOriginalCrudOverloadsAndBoxedReturns() {
        var calls = new ArrayList<String>();
        var manager = manager((proxy, method, args) -> {
            calls.add(method.getName());
            return method.getName().equals("deleteById") ? 1 : List.of();
        });
        var repo = new RepositoryProxyFactory(Repository.class, null, manager).create(CompatDao.class);
        repo.list(Criteria.of());
        repo.list(Criteria.of(), new PageRequest(0, 10));
        assertEquals(Integer.valueOf(1), repo.deleteById(9L));
        assertEquals(List.of("list", "query", "deleteById"), calls);
    }

    private static SimpleEntityManager manager(InvocationHandler handler) {
        return (SimpleEntityManager) Proxy.newProxyInstance(SimpleEntityManager.class.getClassLoader(),
                new Class<?>[]{SimpleEntityManager.class}, handler);
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface Repository {}

    static class DemoRole {}

    @Repository
    interface PureEntityDao extends EntityDao<DemoRole, String> {}

    @Repository
    interface CompatDao extends PureEntityDao {
        List<DemoRole> list(Criteria criteria);
        List<DemoRole> list(Criteria criteria, PageRequest page);
        Integer deleteById(long id);
    }
}
