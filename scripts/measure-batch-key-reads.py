"""Emit the batch lookup comparison SQL for a fresh, disposable database."""

import argparse


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dialect", choices=["postgres", "mysql"])
    postgres = parser.parse_args().dialect == "postgres"

    if not postgres:
        print("CREATE DATABASE batch_cost; USE batch_cost;")
    print("SELECT version();")
    print("""
        CREATE TABLE target (
            id integer PRIMARY KEY, lookup_key integer NOT NULL,
            visible integer NOT NULL, payload varchar(128) NOT NULL
        );
    """)
    if postgres:
        print("""
            INSERT INTO target
            SELECT n, n, n % 2, repeat('x', 128) FROM generate_series(1, 50000) AS n;
        """)
    else:
        print("""
            CREATE TABLE digits (n integer PRIMARY KEY);
            INSERT INTO digits VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9);
            INSERT INTO target
            SELECT n, n, MOD(n, 2), REPEAT('x', 128)
            FROM (
                SELECT a.n + b.n * 10 + c.n * 100 + d.n * 1000 + e.n * 10000 AS n
                FROM digits a CROSS JOIN digits b CROSS JOIN digits c CROSS JOIN digits d CROSS JOIN digits e
            ) AS seq
            WHERE n BETWEEN 1 AND 50000;
        """)

    # Use the same selectivity and inline the integer binds in both SQL shapes.
    predicates = [f"lookup_key = {1500 * key}" for key in range(1, 33)]
    baseline = " UNION ALL ".join(
        f"SELECT payload, {index} AS position FROM target WHERE (visible = 0) AND ({predicate})"
        for index, predicate in enumerate(predicates)
    )
    cases = ", ".join(f"CASE WHEN {predicate} THEN {index} END" for index, predicate in enumerate(predicates))
    positions = f"ARRAY_TO_STRING(ARRAY[{cases}], ',')" if postgres else f"CONCAT_WS(',', {cases})"
    revised = f"SELECT payload, {positions} AS position FROM target WHERE (visible = 0) AND ("
    revised += " OR ".join(predicates) + ")"

    for indexed in (False, True):
        if indexed:
            print("CREATE INDEX target_lookup ON target (lookup_key);")
        print("ANALYZE target;" if postgres else "ANALYZE TABLE target;")
        for name, query in (("baseline", baseline), ("revised", revised)):
            print(f"SELECT '{name} indexed={indexed}' AS measurement;")
            if postgres:
                print(f"EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SUMMARY ON) {query};")
            else:
                print(f"EXPLAIN {query};")
                print("FLUSH STATUS;")
                print(query + ";")
                print("""
                    SHOW SESSION STATUS WHERE Variable_name IN
                        ('Handler_read_key', 'Handler_read_next', 'Handler_read_rnd_next');
                """)


if __name__ == "__main__":
    main()
