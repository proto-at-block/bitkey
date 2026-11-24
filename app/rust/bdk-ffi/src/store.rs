use crate::error::PersistenceError;
use crate::types::ChangeSet;

use bdk_wallet::{rusqlite::Connection as BdkConnection, WalletPersister};

use std::ops::DerefMut;
use std::sync::{Arc, Mutex};

/// Definition of a wallet persistence implementation.
#[uniffi::export(with_foreign)]
pub trait Persistence: Send + Sync {
    /// Initialize the total aggregate `ChangeSet` for the underlying wallet.
    fn initialize(&self) -> Result<Arc<ChangeSet>, PersistenceError>;

    /// Persist a `ChangeSet` to the total aggregate changeset of the wallet.
    fn persist(&self, changeset: Arc<ChangeSet>) -> Result<(), PersistenceError>;
}

pub(crate) enum PersistenceType {
    Custom(Arc<dyn Persistence>),
    Sql(Mutex<BdkConnection>),
}

/// Wallet backend implementations.
#[derive(uniffi::Object)]
pub struct Persister {
    pub(crate) inner: Mutex<PersistenceType>,
}

#[uniffi::export]
impl Persister {
    /// Create a new Sqlite connection at the specified file path.
    #[uniffi::constructor]
    pub fn new_sqlite(path: String) -> Result<Self, PersistenceError> {
        let conn = BdkConnection::open(path)?;
        Ok(Self {
            inner: PersistenceType::Sql(conn.into()).into(),
        })
    }

    /// Create a new connection in memory.
    #[uniffi::constructor]
    pub fn new_in_memory() -> Result<Self, PersistenceError> {
        let conn = BdkConnection::open_in_memory()?;
        Ok(Self {
            inner: PersistenceType::Sql(conn.into()).into(),
        })
    }

    /// Use a native persistence layer.
    #[uniffi::constructor]
    pub fn custom(persistence: Arc<dyn Persistence>) -> Self {
        Self {
            inner: PersistenceType::Custom(persistence).into(),
        }
    }

    /// Drop every table that `bdk_wallet`'s sqlite persistence creates, so the next
    /// `Wallet::create` on this connection starts from an empty changeset.
    ///
    /// Tables that belong to anyone else in the same file are left untouched. The `bdk_schemas`
    /// bookkeeping table goes too, so the fresh wallet runs its schema migrations from scratch
    /// instead of finding versions it never wrote. Only sqlite persisters support this.
    pub fn reset_bdk_tables(&self) -> Result<(), PersistenceError> {
        let lock = self.inner.lock().unwrap();
        match &*lock {
            PersistenceType::Sql(conn) => {
                let conn = conn.lock().unwrap();
                conn.execute_batch(&reset_bdk_tables_sql())?;
                Ok(())
            }
            PersistenceType::Custom(_) => Err(PersistenceError::Reason {
                error_message: "custom persistence cannot reset bdk tables".to_string(),
            }),
        }
    }
}

/// `DROP TABLE` statements for every `bdk_` table, children before the tables they reference.
fn reset_bdk_tables_sql() -> String {
    use bdk_wallet::chain::rusqlite_impl::SCHEMAS_TABLE_NAME;
    use bdk_wallet::chain::{keychain_txout, local_chain, tx_graph, ConfirmationBlockTime};
    use bdk_wallet::ChangeSet as WalletChangeSet;

    let tables = [
        tx_graph::ChangeSet::<ConfirmationBlockTime>::ANCHORS_TABLE_NAME,
        tx_graph::ChangeSet::<ConfirmationBlockTime>::TXOUTS_TABLE_NAME,
        tx_graph::ChangeSet::<ConfirmationBlockTime>::TXS_TABLE_NAME,
        local_chain::ChangeSet::BLOCKS_TABLE_NAME,
        keychain_txout::ChangeSet::LAST_REVEALED_TABLE_NAME,
        keychain_txout::ChangeSet::DERIVED_SPKS_TABLE_NAME,
        WalletChangeSet::WALLET_TABLE_NAME,
        SCHEMAS_TABLE_NAME,
    ];
    let drops: Vec<String> = tables
        .iter()
        .map(|table| format!("DROP TABLE IF EXISTS {table};"))
        .collect();
    format!("BEGIN; {} COMMIT;", drops.join(" "))
}

impl WalletPersister for PersistenceType {
    type Error = PersistenceError;

    fn initialize(persister: &mut Self) -> Result<bdk_wallet::ChangeSet, Self::Error> {
        match persister {
            PersistenceType::Sql(ref conn) => {
                let mut lock = conn.lock().unwrap();
                let deref = lock.deref_mut();
                Ok(BdkConnection::initialize(deref)?)
            }
            PersistenceType::Custom(any) => any
                .initialize()
                .map(|changeset| changeset.as_ref().clone().into()),
        }
    }

    fn persist(persister: &mut Self, changeset: &bdk_wallet::ChangeSet) -> Result<(), Self::Error> {
        match persister {
            PersistenceType::Sql(ref conn) => {
                let mut lock = conn.lock().unwrap();
                let deref = lock.deref_mut();
                Ok(BdkConnection::persist(deref, changeset)?)
            }
            PersistenceType::Custom(any) => {
                let ffi_changeset: ChangeSet = changeset.clone().into();
                any.persist(Arc::new(ffi_changeset))
            }
        }
    }
}
