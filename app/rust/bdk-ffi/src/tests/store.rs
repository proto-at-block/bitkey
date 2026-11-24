use crate::bitcoin::Network;
use crate::descriptor::Descriptor;
use crate::error::LoadWithPersistError;
use crate::store::{PersistenceType, Persister};
use crate::wallet::Wallet;

use assert_matches::assert_matches;
use std::sync::Arc;

const EXTERNAL: &str = "wpkh(tpubD6NzVbkrYhZ4XJBfEJ6gt9DiVdfWJijsQTCE3jtXByW3Tk6AVGQ3vL1NNxg3SjB7QkJAuutACCQjrXD8zdZSM1ZmBENszCqy49ECEHmD6rf/0/*)";
const INTERNAL: &str = "wpkh(tpubD6NzVbkrYhZ4XJBfEJ6gt9DiVdfWJijsQTCE3jtXByW3Tk6AVGQ3vL1NNxg3SjB7QkJAuutACCQjrXD8zdZSM1ZmBENszCqy49ECEHmD6rf/1/*)";

fn descriptors() -> (Arc<Descriptor>, Arc<Descriptor>) {
    (
        Arc::new(Descriptor::new(EXTERNAL.to_string(), Network::Signet).unwrap()),
        Arc::new(Descriptor::new(INTERNAL.to_string(), Network::Signet).unwrap()),
    )
}

fn execute(persister: &Persister, sql: &str) {
    let lock = persister.inner.lock().unwrap();
    match &*lock {
        PersistenceType::Sql(conn) => conn.lock().unwrap().execute_batch(sql).unwrap(),
        PersistenceType::Custom(_) => unreachable!(),
    }
}

fn table_names(persister: &Persister) -> Vec<String> {
    let lock = persister.inner.lock().unwrap();
    match &*lock {
        PersistenceType::Sql(conn) => {
            let conn = conn.lock().unwrap();
            let mut stmt = conn
                .prepare("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")
                .unwrap();
            stmt.query_map([], |row| row.get::<_, String>(0))
                .unwrap()
                .map(Result::unwrap)
                .collect()
        }
        PersistenceType::Custom(_) => unreachable!(),
    }
}

#[test]
fn reset_bdk_tables_keeps_other_tables_and_empties_the_wallet() {
    let persister = Arc::new(Persister::new_in_memory().unwrap());
    let (external, internal) = descriptors();
    let wallet = Wallet::new(
        external.clone(),
        internal.clone(),
        Network::Signet,
        persister.clone(),
        25,
    )
    .unwrap();
    // Creation already persisted the descriptors; this only flushes anything still staged.
    wallet.persist(persister.clone()).unwrap();
    // A table legacy BDK 0.32 keeps in the same file.
    execute(
        &persister,
        "CREATE TABLE last_derivation_indices (keychain TEXT PRIMARY KEY, value INTEGER); \
         INSERT INTO last_derivation_indices VALUES ('External', 50);",
    );
    assert!(table_names(&persister).contains(&"bdk_wallet".to_string()));

    persister.reset_bdk_tables().unwrap();

    let tables = table_names(&persister);
    assert!(tables.iter().all(|t| !t.starts_with("bdk_")), "{tables:?}");
    assert!(tables.contains(&"last_derivation_indices".to_string()));
    // No wallet left to load, so a fresh one can be created on the same connection.
    let load_error = Wallet::load(external.clone(), internal.clone(), persister.clone(), 25)
        .err()
        .expect("no wallet should load");
    assert_matches!(load_error, LoadWithPersistError::CouldNotLoad);
    Wallet::new(external, internal, Network::Signet, persister, 25).unwrap();
}
