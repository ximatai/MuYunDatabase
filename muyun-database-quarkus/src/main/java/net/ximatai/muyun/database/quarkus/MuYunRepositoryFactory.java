package net.ximatai.muyun.database.quarkus;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.orm.DefaultSimpleEntityManager;
import net.ximatai.muyun.database.core.orm.SimpleEntityManager;
import net.ximatai.muyun.database.jdbi.repository.RepositoryProxyFactory;
import org.jdbi.v3.core.Jdbi;

import java.util.Objects;

public class MuYunRepositoryFactory {

    private final RepositoryProxyFactory delegate;

    public MuYunRepositoryFactory(IDatabaseOperations<?> operations, Jdbi jdbi) {
        this(operations, jdbi, new DefaultSimpleEntityManager(operations));
    }

    public MuYunRepositoryFactory(IDatabaseOperations<?> operations,
                                  Jdbi jdbi,
                                  SimpleEntityManager entityManager) {
        Objects.requireNonNull(operations, "operations");
        delegate = new RepositoryProxyFactory(MuYunRepository.class, jdbi, entityManager);
    }

    public <T> T create(Class<T> daoType) {
        return delegate.create(daoType);
    }
}
