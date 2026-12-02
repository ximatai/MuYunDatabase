package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.IMetaDataLoader;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import org.junit.jupiter.api.Test;

import java.sql.Array;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeTableGatewayTest {

    @Test
    void shouldMapFieldsForInsertPatchAndDelete() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        assertEquals("r-1", gateway.insert(Map.of("id", "r-1", "title", "First")));
        assertEquals(Map.of("id", "r-1", "record_title", "First"), operations.insertValues);

        assertEquals(1, gateway.patchWhere(Map.of("title", "Updated"), Map.of("id", "r-1", "version", 1)));
        assertEquals(Map.of("record_title", "Updated"), operations.patchValues);
        assertEquals(Map.of("id", "r-1", "version", 1), operations.whereValues);

        assertEquals(1, gateway.deleteWhere(Map.of("id", "r-1")));
        assertEquals(Map.of("id", "r-1"), operations.whereValues);
    }

    @Test
    void shouldQueryPageAndCountWithCriteriaAndSort() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        List<Map<String, Object>> records = gateway.query(
                Criteria.of().eq("title", "First"),
                PageRequest.of(2, 10),
                Sort.desc("version")
        );

        assertEquals(List.of(Map.of("id", "r-1")), records);
        assertTrue(operations.querySql.contains("FROM \"public\".\"runtime_record\""));
        assertTrue(operations.querySql.contains("\"record_title\" = :p0"));
        assertTrue(operations.querySql.contains("ORDER BY \"version\" DESC"));
        assertEquals(10, operations.queryParams.get("limit"));
        assertEquals(10, operations.queryParams.get("offset"));

        PageResult<Map<String, Object>> page = gateway.pageQuery(Criteria.of().eq("title", "First"), PageRequest.of(1, 10));

        assertEquals(7L, page.getTotal());
        assertEquals(1, page.getRecords().size());
        assertTrue(operations.rowSql.contains("COUNT(*)"));
    }

    @Test
    void shouldProjectOnlySelectedFieldsInOrderWithTypedValuesAndNulls() {
        CapturingOperations operations = new CapturingOperations();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("v_status", "enabled");
        row.put("RECORD_TITLE", null);
        operations.queryResult = List.of(row);
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .field("title", "record_title", ColumnType.VARCHAR, String.class)
                .field("status", "v_status", ColumnType.VARCHAR, RuntimeStatus.class)
                .build(), new RuntimeStatusCodeConverter());

        var result = gateway.queryFields(List.of("title", "status"),
                Criteria.of().eq("id", "r-1"), PageRequest.of(2, 5), Sort.desc("id"));

        assertEquals(1, result.size());
        assertEquals(List.of("title", "status"), List.copyOf(result.getFirst().keySet()));
        assertNull(result.getFirst().get("title"));
        assertEquals(RuntimeStatus.ENABLED, result.getFirst().get("status"));
        assertEquals("SELECT \"record_title\", \"v_status\" FROM \"public\".\"runtime_record\" "
                + "WHERE \"id\" = :p0 ORDER BY \"id\" DESC LIMIT :limit OFFSET :offset", operations.querySql);
        assertEquals(Map.of("p0", "r-1", "limit", 5, "offset", 5), operations.queryParams);
        assertNull(operations.rowSql);
    }

    @Test
    void shouldRejectEmptyUnknownDuplicateOrUnmappedFieldProjectionBeforeQuerying() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = aggregateGateway(operations);
        for (List<String> fields : List.<List<String>>of(List.of(), List.of("unknown"),
                List.of("record_title"), List.of("title", "title"), List.of("title AS alias"))) {
            var failure = assertThrows(OrmException.class,
                    () -> gateway.queryFields(fields, Criteria.of(), PageRequest.of(1, 10)));
            assertEquals(OrmException.Code.INVALID_CRITERIA, failure.getCode());
        }
        var legacy = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);
        var failure = assertThrows(OrmException.class,
                () -> legacy.queryFields(List.of("title"), Criteria.of(), PageRequest.of(1, 10)));
        assertEquals(OrmException.Code.INVALID_MAPPING, failure.getCode());
        assertNull(operations.querySql);
    }

    @Test
    void shouldCheckExistenceWithBoundCriteriaAndAConstantProjection() {
        CapturingOperations operations = new CapturingOperations();
        operations.rowResult = Map.of("1", 1);
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        assertTrue(gateway.exists(Criteria.of().eq("title", "First")));
        assertEquals("SELECT 1 FROM \"public\".\"runtime_record\" WHERE \"record_title\" = :p0 LIMIT 1",
                operations.rowSql);
        assertEquals(Map.of("p0", "First"), operations.rowParams);
        assertNull(operations.querySql);
    }

    @Test
    void shouldCheckAnyRowWhenCriteriaAreEmpty() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        operations.rowResult = null;
        assertFalse(gateway.exists(Criteria.of()));
        assertEquals("SELECT 1 FROM \"public\".\"runtime_record\" LIMIT 1", operations.rowSql);
        assertEquals(Map.of(), operations.rowParams);

        operations.rowResult = Map.of();
        assertFalse(gateway.exists(Criteria.of()));

        operations.rowResult = Map.of("1", 1);
        assertTrue(gateway.exists(Criteria.of()));
    }

    @Test
    void shouldKeepEmptyInCriteriaFalseForExistence() {
        CapturingOperations operations = new CapturingOperations();
        operations.rowResult = null;
        RuntimeTableGateway gateway = aggregateGateway(operations);

        assertFalse(gateway.exists(Criteria.of().in("title", List.of())));
        assertEquals("SELECT 1 FROM \"public\".\"runtime_record\" WHERE 1 = 0 LIMIT 1", operations.rowSql);
        assertEquals(Map.of(), operations.rowParams);
    }

    @Test
    void shouldRejectInvalidExistenceCriteriaBeforeQuerying() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = aggregateGateway(operations);

        assertThrows(NullPointerException.class, () -> gateway.exists(null));
        OrmException unknownField = assertThrows(OrmException.class,
                () -> gateway.exists(Criteria.of().eq("missing", "First")));
        assertEquals(OrmException.Code.INVALID_CRITERIA, unknownField.getCode());
        OrmException unsafeField = assertThrows(OrmException.class,
                () -> gateway.exists(Criteria.of().eq("record_title DESC", "First")));
        assertEquals(OrmException.Code.INVALID_CRITERIA, unsafeField.getCode());
        assertNull(operations.rowSql);
        assertNull(operations.querySql);
    }

    @Test
    void shouldListWithoutPagingSql() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        List<Map<String, Object>> records = gateway.listColumns(
                Criteria.of().eq("title", "First"),
                Sort.desc("version")
        );

        assertEquals(List.of(Map.of("id", "r-1")), records);
        assertTrue(operations.querySql.contains("FROM \"public\".\"runtime_record\""));
        assertTrue(operations.querySql.contains("\"record_title\" = :p0"));
        assertTrue(operations.querySql.contains("ORDER BY \"version\" DESC"));
        assertTrue(!operations.querySql.contains("LIMIT"), "Unpaged SQL should not contain LIMIT: " + operations.querySql);
        assertTrue(!operations.querySql.contains("OFFSET"), "Unpaged SQL should not contain OFFSET: " + operations.querySql);
    }

    @Test
    void shouldAggregateCurrentCriteriaWithSafeFieldsAndGroupBy() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("g0", "math", "a0", 3L, "a1", new java.math.BigDecimal("33.10")));
        RuntimeTableGateway gateway = aggregateGateway(operations);

        List<Map<String, Object>> rows = gateway.aggregate(Criteria.of().eq("title", "First"),
                AggregateQuery.groupBy(List.of("category"), List.of(
                        AggregateSelection.count("count"),
                        AggregateSelection.of("amount", AggregateOperation.SUM, "amount"))));

        assertEquals(List.of(Map.of("category", "math", "count", 3L,
                "amount", new java.math.BigDecimal("33.10"))), rows);
        assertTrue(operations.querySql.contains("COUNT(*) AS a0"));
        assertTrue(operations.querySql.contains("SUM(\"amount\") AS a1"));
        assertTrue(operations.querySql.contains("GROUP BY \"category\""));
        assertTrue(operations.querySql.contains("\"record_title\" = :p0"));
    }

    @Test
    void shouldBuildAndReturnStructuredAggregateResults() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("g0", "math", "a0", 3L, "a1", new java.math.BigDecimal("33.10")));
        RuntimeTableGateway gateway = aggregateGateway(operations);
        AggregateQuery query = AggregateQuery.builder()
                .groupBy("category")
                .count("count")
                .sum("amount", "amountSum")
                .build();

        AggregateResult result = gateway.aggregateResult(Criteria.of(), query);

        assertEquals(query, result.query());
        assertEquals(List.of(new AggregateRow(Map.of("category", "math", "count", 3L,
                "amountSum", new java.math.BigDecimal("33.10")))), result.rows());
        assertEquals(3L, result.rows().get(0).value("count"));
        assertTrue(result.rows().get(0).asMap().containsKey("amountSum"));
    }

    @Test
    void shouldValidateAggregateProjectionKeysAndCountSemantics() {
        assertThrows(IllegalArgumentException.class, () -> AggregateQuery.groupBy(List.of("category"), List.of(
                AggregateSelection.count("category")
        )));
        assertThrows(IllegalArgumentException.class, () -> AggregateSelection.of("count", AggregateOperation.COUNT, "id"));
        assertThrows(IllegalArgumentException.class, () -> new AggregateQuery(List.of(" category ", "category"), List.of(
                AggregateSelection.count("count")
        )));
        assertThrows(IllegalArgumentException.class, () -> new AggregateQuery(List.of(), java.util.Arrays.asList(
                AggregateSelection.count("count"), null
        )));

        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway legacyGateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);
        OrmException exception = assertThrows(OrmException.class,
                () -> legacyGateway.aggregateResult(Criteria.of(), AggregateQuery.of(List.of(AggregateSelection.count("count")))));
        assertEquals(OrmException.Code.INVALID_MAPPING, exception.getCode());
    }

    @Test
    void shouldApplyRuntimeFieldCodecToAggregateGroupValues() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("g0", "enabled", "a0", "enabled", "a1", 2L));
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .field("status", "status", ColumnType.VARCHAR, RuntimeStatus.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta, new RuntimeStatusCodeConverter());

        List<Map<String, Object>> rows = gateway.aggregate(Criteria.of(), AggregateQuery.groupBy(List.of("status"), List.of(
                AggregateSelection.of("firstStatus", AggregateOperation.MIN, "status"),
                AggregateSelection.count("count")
        )));

        assertEquals(List.of(Map.of("status", RuntimeStatus.ENABLED, "firstStatus", RuntimeStatus.ENABLED, "count", 2L)), rows);
    }

    @Test
    void shouldRejectAggregateOperationsUnsupportedByRuntimeFieldMetadata() {
        CapturingOperations operations = new CapturingOperations();
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .field("status", "status", ColumnType.VARCHAR, String.class)
                .jsonSet("tags", "tags", Set.class, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        OrmException sumException = assertThrows(OrmException.class,
                () -> gateway.aggregate(Criteria.of(), AggregateQuery.of(List.of(
                        AggregateSelection.of("total", AggregateOperation.SUM, "status")
                ))));
        assertEquals(OrmException.Code.INVALID_CRITERIA, sumException.getCode());

        OrmException minException = assertThrows(OrmException.class,
                () -> gateway.aggregate(Criteria.of(), AggregateQuery.of(List.of(
                        AggregateSelection.of("firstTag", AggregateOperation.MIN, "tags")
                ))));
        assertEquals(OrmException.Code.INVALID_CRITERIA, minException.getCode());
        assertEquals(null, operations.querySql);
    }

    @Test
    void shouldApplyStableAggregateResultTypesAndRejectUngroupableFields() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("a0", "3", "a1", 12, "a2", "2.50"));
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .field("amount", "amount", ColumnType.NUMERIC, java.math.BigDecimal.class)
                .jsonSet("tags", "tags", Set.class, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        List<Map<String, Object>> rows = gateway.aggregate(Criteria.of(), AggregateQuery.of(List.of(
                AggregateSelection.count("count"),
                AggregateSelection.of("sum", AggregateOperation.SUM, "amount"),
                AggregateSelection.of("avg", AggregateOperation.AVG, "amount")
        )));

        assertEquals(List.of(Map.of("count", 3L, "sum", new java.math.BigDecimal("12"),
                "avg", new java.math.BigDecimal("2.50"))), rows);
        OrmException groupByException = assertThrows(OrmException.class,
                () -> gateway.aggregate(Criteria.of(), AggregateQuery.groupBy(List.of("tags"), List.of(
                        AggregateSelection.count("count")
                ))));
        assertEquals(OrmException.Code.INVALID_CRITERIA, groupByException.getCode());
    }

    @Test
    void shouldMapQueryRowsToFieldsWhenRuntimeColumnMapperIsProvided() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("id", "r-1", "record_title", "First", "version", 2));
        RuntimeColumnMapper mapper = RuntimeColumnMapper.of(Map.of(
                "id", "id",
                "title", "record_title",
                "version", "version"
        ));
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", mapper);

        List<Map<String, Object>> records = gateway.query(
                Criteria.of().eq("title", "First"),
                PageRequest.of(1, 10)
        );

        assertEquals(List.of(Map.of("id", "r-1", "title", "First", "version", 2)), records);

        List<Map<String, Object>> columnRecords = gateway.queryColumns(
                Criteria.of().eq("title", "First"),
                PageRequest.of(1, 10)
        );

        assertEquals(List.of(Map.of("id", "r-1", "record_title", "First", "version", 2)), columnRecords);
    }

    @Test
    void shouldUseRuntimeTableMetaForCollectionCriteriaAndCodec() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of(
                "id", "r-1",
                "json_statuses", "[\"enabled\",\"disabled\"]"
        ));
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .field("jsonStatuses", "json_statuses", ColumnType.JSON_SET, ColumnType.VARCHAR, Set.class, RuntimeStatus.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta, new RuntimeStatusCodeConverter());

        assertEquals("r-1", gateway.insert(Map.of(
                "id", "r-1",
                "jsonStatuses", new LinkedHashSet<>(List.of(RuntimeStatus.ENABLED, RuntimeStatus.DISABLED))
        )));
        assertEquals(Map.of("id", "r-1", "json_statuses", "[\"enabled\",\"disabled\"]"), operations.insertValues);

        List<Map<String, Object>> records = gateway.query(
                Criteria.of().contains("jsonStatuses", RuntimeStatus.ENABLED).isNotEmpty("jsonStatuses"),
                PageRequest.of(1, 10)
        );

        assertTrue(operations.querySql.contains("jsonb_exists(\"json_statuses\"::jsonb, :p0)"));
        assertEquals("enabled", operations.queryParams.get("p0"));
        assertEquals(List.of(Map.of(
                "id", "r-1",
                "jsonStatuses", new LinkedHashSet<>(List.of(RuntimeStatus.ENABLED, RuntimeStatus.DISABLED))
        )), records);

        List<Map<String, Object>> rawRows = gateway.queryColumns(
                Criteria.of().contains("jsonStatuses", RuntimeStatus.DISABLED),
                PageRequest.of(1, 10)
        );

        assertEquals(List.of(Map.of(
                "id", "r-1",
                "json_statuses", "[\"enabled\",\"disabled\"]"
        )), rawRows);
        assertEquals("disabled", operations.queryParams.get("p0"));

        List<Map<String, Object>> listed = gateway.list(Criteria.of().contains("jsonStatuses", RuntimeStatus.ENABLED));
        assertEquals(List.of(Map.of(
                "id", "r-1",
                "jsonStatuses", new LinkedHashSet<>(List.of(RuntimeStatus.ENABLED, RuntimeStatus.DISABLED))
        )), listed);

        PageResult<Map<String, Object>> rawPage = gateway.pageQueryColumns(
                Criteria.of().contains("jsonStatuses", RuntimeStatus.ENABLED),
                PageRequest.of(1, 10)
        );
        assertEquals(List.of(Map.of(
                "id", "r-1",
                "json_statuses", "[\"enabled\",\"disabled\"]"
        )), rawPage.getRecords());

        long total = gateway.count(Criteria.of().contains("jsonStatuses", RuntimeStatus.ENABLED));
        assertEquals(7L, total);
        assertTrue(operations.rowSql.contains("jsonb_exists(\"json_statuses\"::jsonb, :p0)"));
        assertEquals("enabled", operations.rowParams.get("p0"));
    }

    @Test
    void shouldUseRuntimeTableMetaIdColumnForWrites() {
        CapturingOperations operations = new CapturingOperations();
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("bizId", "biz_id", ColumnType.VARCHAR, String.class)
                .field("title", "record_title", ColumnType.VARCHAR, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        assertEquals("b-1", gateway.insert(Map.of("bizId", "b-1", "title", "First")));
        assertEquals(Map.of("biz_id", "b-1", "record_title", "First"), operations.insertValues);
        assertEquals("biz_id", operations.insertPkName);

        assertEquals(1, gateway.patchWhere(
                Map.of("bizId", "b-2", "title", "Updated"),
                Map.of("bizId", "b-1")
        ));
        assertEquals(Map.of("record_title", "Updated"), operations.patchValues);
        assertEquals(Map.of("biz_id", "b-1"), operations.whereValues);
        assertEquals("biz_id", operations.patchPkName);
    }

    @Test
    void shouldApplyRuntimeFieldCodecForSetInsertPatchAndDeleteWhere() {
        CapturingOperations operations = new CapturingOperations();
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .csvSet("tags", "tags", Set.class, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        gateway.insert(Map.of(
                "id", "r-1",
                "tags", new LinkedHashSet<>(List.of("a", "b"))
        ));
        assertEquals(Map.of("id", "r-1", "tags", "a,b"), operations.insertValues);

        gateway.patchWhere(
                Map.of("tags", new LinkedHashSet<>(List.of("c", "d"))),
                Map.of("tags", new LinkedHashSet<>(List.of("a", "b")))
        );
        assertEquals(Map.of("tags", "c,d"), operations.patchValues);
        assertEquals(Map.of("tags", "a,b"), operations.whereValues);

        gateway.deleteWhere(Map.of("tags", new LinkedHashSet<>(List.of("c", "d"))));
        assertEquals(Map.of("tags", "c,d"), operations.whereValues);
    }

    @Test
    void shouldWrapRuntimeFieldCodecFailuresWithOrmException() {
        CapturingOperations operations = new CapturingOperations();
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .csvSet("tags", "tags", Set.class, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        OrmException insertException = assertThrows(
                OrmException.class,
                () -> gateway.insert(Map.of("id", "r-1", "tags", List.of("a,b")))
        );
        assertEquals(OrmException.Code.INVALID_ENTITY, insertException.getCode());

        OrmException whereException = assertThrows(
                OrmException.class,
                () -> gateway.deleteWhere(Map.of("tags", List.of("a,b")))
        );
        assertEquals(OrmException.Code.INVALID_CRITERIA, whereException.getCode());
        assertEquals(0, operations.patchCalls);

        OrmException criteriaException = assertThrows(
                OrmException.class,
                () -> gateway.list(Criteria.of().eq("tags", List.of("a,b")))
        );
        assertEquals(OrmException.Code.INVALID_CRITERIA, criteriaException.getCode());
    }

    @Test
    void shouldWrapRuntimeReadCodecFailuresWithOrmException() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("json_tags", "[not-json]"));
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .jsonSet("jsonTags", "json_tags", Set.class, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        OrmException exception = assertThrows(
                OrmException.class,
                () -> gateway.list(Criteria.of().isNotNull("jsonTags"))
        );

        assertEquals(OrmException.Code.INVALID_ENTITY, exception.getCode());
    }

    @Test
    void shouldResolveReturnedRowsByColumnBeforeFieldName() {
        CapturingOperations operations = new CapturingOperations();
        operations.queryResult = List.of(Map.of("other", "[\"enabled\"]"));
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .jsonSet("tags", "other", Set.class, RuntimeStatus.class)
                .field("other", "other_col", ColumnType.VARCHAR, String.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta, new RuntimeStatusCodeConverter());

        List<Map<String, Object>> records = gateway.list(Criteria.of().isNotNull("tags"));

        assertEquals(List.of(Map.of(
                "tags", new LinkedHashSet<>(List.of(RuntimeStatus.ENABLED))
        )), records);
    }

    @Test
    void shouldCompileRuntimePostgresArrayCriteriaFromTableMeta() {
        CapturingOperations operations = new CapturingOperations();
        TableMeta tableMeta = TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .array("scores", "scores", ColumnType.INT, List.class, Integer.class)
                .build();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, tableMeta);

        gateway.listColumns(Criteria.of()
                .contains("scores", 1)
                .containsAny("scores", List.of(2, 3))
                .containsAll("scores", List.of(4, 5))
                .isEmpty("scores"));

        assertTrue(operations.querySql.contains("\"scores\" @> ARRAY[:p0]::int[]"));
        assertTrue(operations.querySql.contains("\"scores\" && ARRAY[:p1, :p2]::int[]"));
        assertTrue(operations.querySql.contains("\"scores\" @> ARRAY[:p3, :p4]::int[]"));
        assertTrue(operations.querySql.contains("(\"scores\" IS NULL OR cardinality(\"scores\") = 0)"));
    }

    @Test
    void runtimeColumnMapperShouldRejectDuplicateColumns() {
        OrmException ex = assertThrows(OrmException.class, () -> RuntimeColumnMapper.of(Map.of(
                "title", "record_title",
                "name", "record_title"
        )));

        assertEquals(OrmException.Code.INVALID_MAPPING, ex.getCode());
    }

    @Test
    void shouldRejectUnknownFieldsBeforeCallingOperations() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        OrmException ex = assertThrows(OrmException.class, () -> gateway.patchWhere(
                Map.of("missing", "x"),
                Map.of("id", "r-1")
        ));

        assertEquals(OrmException.Code.INVALID_CRITERIA, ex.getCode());
        assertEquals(0, operations.patchCalls);
    }

    @Test
    void shouldRejectInsertWithoutEffectiveFields() {
        CapturingOperations operations = new CapturingOperations();
        RuntimeTableGateway gateway = new RuntimeTableGateway(operations, "public", "runtime_record", this::resolveColumn);

        OrmException ex = assertThrows(OrmException.class, () -> gateway.insert(Map.of()));

        assertEquals(OrmException.Code.INVALID_ENTITY, ex.getCode());
    }

    private String resolveColumn(String field) {
        return switch (field) {
            case "id" -> "id";
            case "title", "record_title" -> "record_title";
            case "version" -> "version";
            case "category" -> "category";
            case "amount" -> "amount";
            default -> null;
        };
    }

    private RuntimeTableGateway aggregateGateway(CapturingOperations operations) {
        return new RuntimeTableGateway(operations, TableMeta.builder("public", "runtime_record")
                .id("id", "id", ColumnType.VARCHAR, String.class)
                .field("title", "record_title", ColumnType.VARCHAR, String.class)
                .field("version", "version", ColumnType.INT, Integer.class)
                .field("category", "category", ColumnType.VARCHAR, String.class)
                .field("amount", "amount", ColumnType.NUMERIC, java.math.BigDecimal.class)
                .build());
    }

    private enum RuntimeStatus {
        ENABLED,
        DISABLED
    }

    private static class RuntimeStatusCodeConverter implements DatabaseValueConverter {
        @Override
        public Object toDatabaseValue(Object value) {
            if (value instanceof RuntimeStatus status) {
                return status.name().toLowerCase();
            }
            return DatabaseValueConverter.DEFAULT.toDatabaseValue(value);
        }

        @Override
        public Object fromDatabaseValue(Object value, Class<?> targetType) {
            if (targetType == RuntimeStatus.class && value != null) {
                return RuntimeStatus.valueOf(String.valueOf(value).toUpperCase());
            }
            return DatabaseValueConverter.DEFAULT.fromDatabaseValue(value, targetType);
        }
    }

    static class CapturingOperations implements IDatabaseOperations<Object> {
        private final DBInfo dbInfo = new DBInfo("POSTGRESQL").setName("test_db");
        private Map<String, Object> insertValues;
        private Map<String, Object> patchValues;
        private Map<String, Object> whereValues;
        private String insertPkName;
        private String patchPkName;
        private String querySql;
        private Map<String, Object> queryParams;
        private String rowSql;
        private Map<String, Object> rowParams;
        private Map<String, Object> rowResult = Map.of("total_count", 7L);
        private int patchCalls;
        private List<Map<String, Object>> queryResult = List.of(Map.of("id", "r-1"));

        @Override
        public IMetaDataLoader getMetaDataLoader() {
            throw new UnsupportedOperationException();
        }

        @Override
        public DBInfo getDBInfo() {
            return dbInfo;
        }

        @Override
        public String getPKName() {
            return "id";
        }

        @Override
        public Object insertItem(String schema, String tableName, Map<String, Object> params) {
            this.insertValues = Map.copyOf(params);
            return params.get("id");
        }

        @Override
        public Object insertItem(String schema, String tableName, Map<String, Object> params, String pkName) {
            this.insertValues = Map.copyOf(params);
            this.insertPkName = pkName;
            return params.get(pkName);
        }

        @Override
        public int patchUpdateItemWhere(String schema, String tableName, Map<String, Object> patchParams, Map<String, Object> whereParams) {
            this.patchCalls++;
            this.patchValues = Map.copyOf(patchParams);
            this.whereValues = Map.copyOf(whereParams);
            return 1;
        }

        @Override
        public int patchUpdateItemWhere(String schema,
                                        String tableName,
                                        Map<String, Object> patchParams,
                                        Map<String, Object> whereParams,
                                        String pkName) {
            this.patchCalls++;
            Map<String, Object> safePatch = new LinkedHashMap<>(patchParams);
            safePatch.keySet().removeIf(key -> key.equalsIgnoreCase(pkName));
            this.patchValues = Map.copyOf(safePatch);
            this.whereValues = Map.copyOf(whereParams);
            this.patchPkName = pkName;
            return 1;
        }

        @Override
        public int deleteItemWhere(String schema, String tableName, Map<String, Object> whereParams) {
            this.whereValues = Map.copyOf(whereParams);
            return 1;
        }

        @Override
        public Object insert(String sql, Map<String, Object> params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object insertWithPK(String sql, Map<String, Object> params, Object pk) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Object> batchInsert(String sql, List<Map<String, Object>> paramsList) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, Object> row(String sql, List<Object> params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, Object> row(String sql, Map<String, Object> params) {
            this.rowSql = sql;
            this.rowParams = Map.copyOf(params);
            return rowResult;
        }

        @Override
        public List<Map<String, Object>> query(String sql, Map<String, Object> params) {
            this.querySql = sql;
            this.queryParams = Map.copyOf(params);
            return queryResult;
        }

        @Override
        public List<Map<String, Object>> query(String sql, List<Object> params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int update(String sql, Map<String, Object> params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int update(String sql, List<Object> params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int execute(String sql) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int execute(String sql, Object... params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int execute(String sql, List<Object> params) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Array createArray(List<Object> list, String type) {
            throw new UnsupportedOperationException();
        }
    }
}
