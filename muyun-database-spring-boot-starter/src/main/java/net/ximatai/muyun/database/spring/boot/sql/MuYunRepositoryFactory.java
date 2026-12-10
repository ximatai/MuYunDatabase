package net.ximatai.muyun.database.spring.boot.sql;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.spring.boot.sql.annotation.MuYunRepository;
import org.springframework.core.env.Environment;
import net.ximatai.muyun.database.core.orm.DefaultSimpleEntityManager;
import net.ximatai.muyun.database.core.orm.SimpleEntityManager;
import net.ximatai.muyun.database.jdbi.repository.RepositoryProxyFactory;
import org.jdbi.v3.core.Jdbi;

import java.util.Objects;

public class MuYunRepositoryFactory {

    private final RepositoryProxyFactory delegate;

    public MuYunRepositoryFactory(IDatabaseOperations<?> operations, Environment environment) {
        this(operations, environment, null);
    }

    public MuYunRepositoryFactory(IDatabaseOperations<?> operations, Environment environment, Jdbi jdbi) {
        this(operations, environment, jdbi, new DefaultSimpleEntityManager(operations));
    }

    public MuYunRepositoryFactory(IDatabaseOperations<?> operations,
                                  Environment environment,
                                  Jdbi jdbi,
                                  SimpleEntityManager entityManager) {
        Objects.requireNonNull(operations, "operations");
        Objects.requireNonNull(environment, "environment");
        delegate = new RepositoryProxyFactory(MuYunRepository.class, jdbi, entityManager);
    }

    public <T> T create(Class<T> daoType) {
        return delegate.create(daoType);
    }
}
