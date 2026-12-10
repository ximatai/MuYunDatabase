package net.ximatai.muyun.database.spring.boot.txprobe;

import net.ximatai.muyun.database.core.orm.EntityDao;
import net.ximatai.muyun.database.spring.boot.sql.annotation.MuYunRepository;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.statement.BatchChunkSize;
import org.jdbi.v3.sqlobject.statement.SqlBatch;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

import java.util.List;

@MuYunRepository
public interface TxProbeRepository extends EntityDao<TxProbeOrmEntity, String> {

    default String queryFields(String field) {
        return "default:" + field;
    }

    @SqlQuery("select v_name from tx_probe_orm where id = :id and v_name = :name")
    String queryFields(@Bind("id") String id, @Bind("name") String name);

    @SqlUpdate("insert into tx_probe_sql(id, v_name) values(:id, :name)")
    int insertSql(@Bind("id") String id, @Bind("name") String name);

    @SqlBatch("insert into tx_probe_sql(id, v_name) values(:id, :name)")
    @BatchChunkSize(2)
    int[] insertSqlBatch(@Bind("id") List<String> ids, @Bind("name") String name);

    @SqlQuery("select count(*) from tx_probe_sql")
    Integer countSqlRows();
}
