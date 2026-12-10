package net.ximatai.muyun.database.spring.boot.sql.internal;

public final class EntityDaoTypeResolver {

    private EntityDaoTypeResolver() {
    }

    public static EntityDaoTypes resolve(Class<?> daoType) {
        var types = net.ximatai.muyun.database.jdbi.repository.EntityDaoTypeResolver.resolve(daoType);
        return types == null ? null : new EntityDaoTypes(types.entityType(), types.idType());
    }

    public record EntityDaoTypes(Class<?> entityType, Class<?> idType) {
    }
}
