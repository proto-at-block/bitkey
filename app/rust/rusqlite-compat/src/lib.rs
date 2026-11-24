//! Forward the rusqlite API used by BDK to the maintained implementation.
//!
//! See the adjacent README for the dependency constraint and security rationale.

pub use rusqlite_patched::*;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cached_statements_preserve_checked_unsigned_values() {
        let connection = Connection::open_in_memory().unwrap();
        connection
            .execute_batch("CREATE TABLE amounts (value INTEGER NOT NULL)")
            .unwrap();
        for value in [0u64, 2_100_000_000_000_000, i64::MAX as u64] {
            connection
                .prepare_cached("INSERT INTO amounts VALUES (?1)")
                .unwrap()
                .execute([value])
                .unwrap();
        }
        let mut statement = connection
            .prepare_cached("SELECT value FROM amounts")
            .unwrap();
        let values: Vec<u64> = statement
            .query_map([], |row| row.get(0))
            .unwrap()
            .collect::<Result<_>>()
            .unwrap();
        assert_eq!(values, [0, 2_100_000_000_000_000, i64::MAX as u64]);
        assert!(connection
            .execute("INSERT INTO amounts VALUES (?1)", [u64::MAX])
            .is_err());
        assert!(connection
            .query_row("SELECT -1", [], |row| row.get::<_, u64>(0))
            .is_err());
    }

    #[test]
    fn second_connection_reads_committed_wal_data() {
        let path = std::env::temp_dir().join(format!(
            "bitkey-sqlite-{}-{}.db",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let connection = Connection::open(&path).unwrap();
        connection
            .execute_batch("PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0; CREATE TABLE wallet_data (value INTEGER NOT NULL); INSERT INTO wallet_data VALUES (2100000000000000)")
            .unwrap();
        // Keep the writer open so the second connection must read the WAL.
        assert!(path.with_extension("db-wal").exists());
        let reopened = Connection::open(&path).unwrap();
        let amount = reopened
            .query_row("SELECT value FROM wallet_data", [], |row| {
                row.get::<_, u64>(0)
            })
            .unwrap();
        assert_eq!(amount, 2_100_000_000_000_000);
        drop(reopened);
        drop(connection);
        std::fs::remove_file(path).unwrap();
    }
}
