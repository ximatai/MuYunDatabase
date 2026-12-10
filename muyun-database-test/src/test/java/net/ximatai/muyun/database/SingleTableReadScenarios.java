package net.ximatai.muyun.database;

import net.ximatai.muyun.database.core.annotation.Column;
import net.ximatai.muyun.database.core.annotation.Id;
import net.ximatai.muyun.database.core.annotation.Table;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.orm.AggregateHaving;
import net.ximatai.muyun.database.core.orm.AggregateQuery;
import net.ximatai.muyun.database.core.orm.Criteria;
import net.ximatai.muyun.database.core.orm.CursorPage;
import net.ximatai.muyun.database.core.orm.DefaultSimpleEntityManager;
import net.ximatai.muyun.database.core.orm.EntityMetaResolver;
import net.ximatai.muyun.database.core.orm.OrmException;
import net.ximatai.muyun.database.core.orm.PageRequest;
import net.ximatai.muyun.database.core.orm.RuntimeTableGateway;
import net.ximatai.muyun.database.core.orm.SeekCursor;
import net.ximatai.muyun.database.core.orm.Sort;
import net.ximatai.muyun.database.core.orm.TableMeta;
import net.ximatai.muyun.database.jdbi.JdbiDatabaseOperations;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class SingleTableReadScenarios {
    private final JdbiDatabaseOperations<String> db;
    private final RecordingOperations reads;
    private final DefaultSimpleEntityManager orm;
    private final RuntimeTableGateway runtime;

    SingleTableReadScenarios(JdbiDatabaseOperations<String> db, Jdbi jdbi, JdbiMetaDataLoader loader) {
        this.db = db;
        this.reads = new RecordingOperations(jdbi, loader);
        this.orm = new DefaultSimpleEntityManager(reads);
        this.runtime = RuntimeTableGateway.of(reads, new EntityMetaResolver().resolve(Sale.class).asTableMeta());
        db.execute("drop table if exists read_contract_sale");
        db.execute("""
                create table read_contract_sale (
                    sale_id integer primary key,
                    v_code varchar(50) unique,
                    i_parent integer,
                    i_rank integer,
                    v_group varchar(50),
                    n_amount decimal(18, 4),
                    i_visible integer,
                    large_payload text
                )
                """);
    }

    void seekAndResume() {
        seed();
        Criteria visible = visible();
        var order = Sort.desc("rank");
        var first = orm.seek(Sale.class, visible, 2, null, order);
        var same = runtime.seek(visible, 2, null, Sort.desc("i_rank"));
        assertEquals(List.of(1, 2), first.records().stream().map(sale -> sale.id).toList());
        assertEquals(List.of(1, 2), same.records().stream().map(row -> row.get("id")).toList());
        assertEquals(first.nextCursor(), same.nextCursor());
        assertTrue(first.hasMore());

        SeekCursor saved = new SeekCursor(first.nextCursor().table(), first.nextCursor().order(), first.nextCursor().values());
        assertThrows(OrmException.class, () -> runtime.seek(visible, 2, saved, Sort.asc("rank")));
        db.execute("delete from read_contract_sale where sale_id in (1, 2)");

        var second = orm.seek(Sale.class, visible, 2, saved, order);
        assertEquals(List.of(3, 4), second.records().stream().map(sale -> sale.id).toList());
        var third = runtime.seek(visible, 2, second.nextCursor(), order);
        assertEquals(List.of(5), third.records().stream().map(row -> row.get("id")).toList());
        assertFalse(third.hasMore());
        assertNotNull(third.nextCursor());
        assertNull(runtime.seek(visible, 2, third.nextCursor(), order).nextCursor());

        var ascending = runtime.seek(visible, 1, null, Sort.asc("rank"), Sort.desc("id"));
        assertEquals(List.of(3), ascending.records().stream().map(row -> row.get("id")).toList());
        assertEquals(List.of(5, 4), runtime.seek(visible, 3, ascending.nextCursor(), Sort.asc("rank"), Sort.desc("id"))
                .records().stream().map(row -> row.get("id")).toList());
        var offsetPage = orm.pageQuery(Sale.class, visible, new PageRequest(1, 1), Sort.asc("id"));
        assertEquals(3L, offsetPage.getTotal());
        assertEquals(4, offsetPage.getRecords().getFirst().id);
        assertEquals(List.of(Map.of("code", "D")), orm.queryFields(Sale.class, List.of("code"),
                visible, new PageRequest(1, 1), Sort.asc("id")));
    }

    void postgresNativeUuidKeys() {
        if (db.getDBInfo().getDatabaseType() != DBInfo.Type.POSTGRESQL) {
            return;
        }
        db.execute("create table read_contract_uuid (id uuid primary key, rank integer)");
        UUID first = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID second = UUID.fromString("00000000-0000-0000-0000-000000000002");
        db.execute("insert into read_contract_uuid values (?, 1), (?, 1)", first, second);
        var uuidTable = RuntimeTableGateway.of(reads, TableMeta.builder("read_contract_uuid")
                .id("id", "id", ColumnType.UUID, UUID.class)
                .field("rank", "rank", ColumnType.INT, Integer.class)
                .build());
        var page = uuidTable.seek(Criteria.of(), 1, null, Sort.asc("rank"));
        assertEquals(first, page.records().getFirst().get("id"));
        assertEquals(second, uuidTable.seek(Criteria.of(), 1, page.nextCursor(), Sort.asc("rank")).records()
                .getFirst().get("id"));
        assertEquals(List.of(second, first), List.copyOf(uuidTable.findFieldsByKeys(
                "id", List.of(second, first), List.of("rank"), Criteria.of(), 2).keySet()));
    }

    void batchesAndAggregates() {
        seed();
        Criteria visible = visible();
        var codes = List.of("E", "missing", "B", "E", "F", "C");
        var rows = orm.findFieldsByKeys(Sale.class, "code", codes, List.of("amount"), visible, 2);
        assertEquals(List.of("E", "B", "C"), List.copyOf(rows.keySet()));
        assertEquals(new BigDecimal("23.0000"), rows.get("B").get("amount"));
        assertTrue(rows.get("E").containsKey("amount"));
        assertNull(rows.get("E").get("amount"));
        assertEquals(3, reads.statements.size());
        assertEquals(List.of("_muyun_batch_position", "n_amount"),
                reads.lastColumns.stream().sorted().toList());
        assertTrue(reads.statements.stream().allMatch(sql -> sql.split("read_contract_sale", -1).length == 2));
        assertTrue(reads.statements.stream().noneMatch(sql -> sql.contains("large_payload") || sql.contains("SELECT *")));
        assertEquals(rows, runtime.findFieldsByKeys("v_code", codes, List.of("amount"), visible, 2));

        var firstAmount = new BigDecimal("33.1");
        var sameAmount = new BigDecimal("33.1000");
        var equivalent = runtime.groupFieldsByKeys("amount", List.of(firstAmount, sameAmount), List.of("code"), visible, 2);
        assertSame(firstAmount, equivalent.keySet().iterator().next());
        assertSame(sameAmount, List.copyOf(equivalent.keySet()).getLast());
        assertEquals(List.of(Map.of("code", "C"), Map.of("code", "D")), equivalent.get(firstAmount));
        assertEquals(equivalent.get(firstAmount), equivalent.get(sameAmount));
        assertNotSame(equivalent.get(firstAmount).getFirst(), equivalent.get(sameAmount).getFirst());
        assertEquals(List.of(5, 2, 3), orm.findByKeys(Sale.class, "code", codes, visible, 2).values().stream()
                .map(sale -> sale.id).toList());
        assertEquals(List.of("E", "B", "C"), List.copyOf(runtime.findByKeys("code", codes, visible, 2).keySet()));

        var parents = List.of(20, 99, 10, 20);
        var groups = runtime.groupFieldsByKeys("parent", parents, List.of("code"), visible, 2);
        assertEquals(List.of(20, 99, 10), List.copyOf(groups.keySet()));
        assertEquals(List.of(Map.of("code", "C"), Map.of("code", "D"), Map.of("code", "E")), groups.get(20));
        assertEquals(List.of(), groups.get(99));
        assertEquals(List.of(Map.of("code", "A"), Map.of("code", "B")), groups.get(10));
        assertEquals(groups, orm.groupFieldsByKeys(Sale.class, "parent", parents, List.of("code"), visible, 2));
        assertEquals(List.of(3, 4, 5), orm.groupByKeys(Sale.class, "parent", parents, visible, 2).get(20).stream()
                .map(sale -> sale.id).toList());
        assertEquals(List.of(3, 4, 5), runtime.groupByKeys("parent", parents, visible, 2).get(20).stream()
                .map(row -> row.get("id")).toList());
        assertThrows(OrmException.class, () -> runtime.findByKeys("parent", List.of(10), visible, 2));
        int requests = reads.statements.size();
        assertEquals(Map.of(), runtime.findByKeys("code", List.of(), visible, 2));
        assertEquals(requests, reads.statements.size());

        var ranked = AggregateQuery.builder().groupBy("category").sum("amount", "total").count("sales")
                .having("total", AggregateHaving.Operator.GE, new BigDecimal("33.1000"))
                .orderBy(Sort.desc("total")).build();
        var aggregate = runtime.aggregateResult(visible, ranked);
        assertEquals(aggregate, orm.aggregateResult(Sale.class, visible, ranked));
        assertEquals(Arrays.asList("a", "b", null), aggregate.rows().stream()
                .map(row -> row.value("category")).toList());
        assertEquals(new BigDecimal("33.1000"), aggregate.rows().getFirst().value("total"));
        assertEquals(2L, aggregate.rows().getFirst().value("sales"));
        var page = orm.pageAggregate(Sale.class, visible, ranked, new PageRequest(1, 2));
        assertEquals(3, page.getTotal());
        assertEquals(Arrays.asList("b", null), page.getRecords().stream().map(row -> row.value("category")).toList());

        var top = AggregateQuery.builder().groupBy("category").sum("amount", "total")
                .having("total", AggregateHaving.Operator.IS_NOT_NULL)
                .orderBy(Sort.desc("total"), Sort.desc("category")).top(2).build();
        assertEquals(List.of("b", "a"), runtime.aggregateResult(visible, top).rows().stream()
                .map(row -> row.value("category")).toList());
        assertEquals(2, runtime.pageAggregate(visible, top, new PageRequest(2, 1)).getTotal());
        assertTrue(runtime.pageAggregate(visible, top, new PageRequest(2, 1)).getRecords().isEmpty());
        var nullSum = AggregateQuery.builder().groupBy("category").sum("amount", "total")
                .having("total", AggregateHaving.Operator.IS_NULL).build();
        assertEquals("c", runtime.aggregateResult(visible, nullSum).rows().getFirst().value("category"));
        var emptyGlobal = AggregateQuery.builder().count("rows").having("rows", AggregateHaving.Operator.GT, 0).build();
        assertEquals(0, runtime.pageAggregate(Criteria.of().eq("visible", -1), emptyGlobal, new PageRequest(0, 2)).getTotal());
    }

    void exportsInBoundedProjectedBatches(Jdbi jdbi, Path output) throws IOException {
        int total = 1025;
        int batchSize = 128;
        int payloadSize = 8192;
        String payload = "x".repeat(payloadSize);
        jdbi.useHandle(handle -> {
            var batch = handle.prepareBatch("""
                    insert into read_contract_sale (sale_id, v_code, i_rank, i_visible, large_payload)
                    values (?, ?, ?, 1, ?)
                    """);
            for (int id = 1; id <= total; id++) {
                batch.bind(0, id).bind(1, "sale-" + id).bind(2, id % 7).bind(3, payload).add();
            }
            batch.execute();
        });

        SeekCursor after = null;
        var filter = visible();
        int exported = 0;
        long startingHeap = usedHeap();
        long peakObservedHeap = startingHeap;
        try (var writer = Files.newBufferedWriter(output)) {
            CursorPage<Map<String, Object>> page;
            do {
                page = runtime.seekFields(List.of("code"), filter, batchSize, after, Sort.asc("rank"));
                assertTrue(page.records().size() <= batchSize);
                for (var row : page.records()) {
                    assertEquals(List.of("code"), List.copyOf(row.keySet()));
                    writer.write((String) row.get("code"));
                    writer.newLine();
                    exported++;
                }
                after = page.nextCursor();
                peakObservedHeap = Math.max(peakObservedHeap, usedHeap());
            } while (page.hasMore());
        }
        assertEquals(total, exported);
        assertEquals(total, Files.readAllLines(output).stream().distinct().count());
        assertEquals(9, reads.statements.size());
        assertEquals(129, reads.largestResult);
        assertEquals(List.of("i_rank", "sale_id", "v_code"), reads.lastColumns.stream().sorted().toList());
        assertTrue(reads.statements.stream().noneMatch(sql -> sql.contains("large_payload") || sql.contains("OFFSET")));
        System.out.printf("read-export: rows=%d SQL=%d SQL columns=%s batch=%d max JDBC rows=%d "
                        + "omitted payload=%d bytes/row CSV=%d bytes heap start=%d bytes peak sampled=%d bytes%n",
                exported, reads.statements.size(), reads.lastColumns, batchSize, reads.largestResult,
                payloadSize, Files.size(output), startingHeap, peakObservedHeap);
    }

    private static long usedHeap() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static Criteria visible() {
        // The unparenthesized OR also checks that additional seek and batch predicates are ANDed with the entire filter.
        return Criteria.of().eq("visible", 1).orEq("visible", 2);
    }

    private void seed() {
        db.execute("""
                insert into read_contract_sale values
                    (1, 'A', 10, 20, 'a', 10.10, 1, 'large'),
                    (2, 'B', 10, 20, 'a', 23.00, 1, 'large'),
                    (3, 'C', 20, 10, 'b', 33.10, 2, 'large'),
                    (4, 'D', 20, null, null, 33.10, 1, 'large'),
                    (5, 'E', 20, null, 'c', null, 2, 'large'),
                    (6, 'F', 10, 30, 'c', 100.00, 0, 'large')
                """);
    }

    @Table(name = "read_contract_sale")
    static class Sale {
        @Id(name = "sale_id") Integer id;
        @Column(name = "v_code", length = 50) String code;
        @Column(name = "i_parent") Integer parent;
        @Column(name = "i_rank") Integer rank;
        @Column(name = "v_group", length = 50) String category;
        @Column(name = "n_amount", precision = 18, scale = 4) BigDecimal amount;
        @Column(name = "i_visible") Integer visible;
        @Column(name = "large_payload") String payload;
    }

    private static final class RecordingOperations extends JdbiDatabaseOperations<String> {
        private final List<String> statements = new ArrayList<>();
        private List<String> lastColumns = List.of();
        private int largestResult;

        private RecordingOperations(Jdbi jdbi, JdbiMetaDataLoader loader) {
            super(jdbi, loader, String.class, "sale_id");
        }

        @Override
        public Map<String, Object> row(String sql, Map<String, Object> params) {
            Map<String, Object> row = super.row(sql, params);
            statements.add(sql);
            return row;
        }

        @Override
        public List<Map<String, Object>> query(String sql, Map<String, Object> params) {
            List<Map<String, Object>> rows = super.query(sql, params);
            statements.add(sql);
            if (!rows.isEmpty()) {
                lastColumns = List.copyOf(rows.getFirst().keySet());
            }
            largestResult = Math.max(largestResult, rows.size());
            return rows;
        }
    }
}
