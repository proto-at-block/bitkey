use database::{
    aws_sdk_dynamodb::error::ProvideErrorMetadata,
    ddb::{try_to_attribute_val, try_to_item, DatabaseError, Repository},
};
use time::{format_description::well_known::Rfc3339, OffsetDateTime};
use tracing::{event, instrument, Level};
use types::account::entities::{Account, CommonAccountFields};

use super::AccountRepository;

impl AccountRepository {
    #[instrument(skip(self, account))]
    pub async fn persist(&self, account: &Account) -> Result<(), DatabaseError> {
        let table_name = self.get_table_name().await?;
        let database_object = self.get_database_object();
        let common_fields = account.get_common_fields();
        let updated_account = account
            .update(CommonAccountFields {
                updated_at: OffsetDateTime::now_utc(),
                ..common_fields.to_owned()
            })
            .map_err(|_| DatabaseError::UpdateError(database_object))?;
        let item = try_to_item(updated_account, database_object)?;

        let formatted_updated_at = common_fields.updated_at.format(&Rfc3339).map_err(|err| {
            event!(Level::ERROR, "Could not format updated_at: {:?}", err);
            DatabaseError::PersistenceError(self.get_database_object())
        })?;

        self.get_connection()
            .client
            .put_item()
            .table_name(table_name)
            .set_item(Some(item))
            .condition_expression("attribute_not_exists(updated_at) OR updated_at = :updated_at")
            .expression_attribute_values(
                ":updated_at",
                try_to_attribute_val(formatted_updated_at, database_object)?,
            )
            .send()
            .await
            .map_err(|err| {
                let service_err = err.into_service_error();
                event!(
                    Level::ERROR,
                    "Could not persist account: {service_err:?} with message: {:?}",
                    service_err.message()
                );
                DatabaseError::PersistenceError(self.get_database_object())
            })?;
        Ok(())
    }
}

/// A successful mutation and its Action Proof receipt must commit together.
/// Otherwise a delayed retry could reapply an old root after a newer replacement.
#[cfg(feature = "anti_replay")]
impl AccountRepository {
    pub async fn persist_with_replay_receipt(
        &self,
        account: &Account,
        receipt: Option<database::aws_sdk_dynamodb::types::TransactWriteItem>,
    ) -> Result<bool, DatabaseError> {
        use database::aws_sdk_dynamodb::{
            operation::transact_write_items::TransactWriteItemsError,
            types::{Put, TransactWriteItem},
        };

        let database_object = self.get_database_object();
        let common_fields = account.get_common_fields();
        let updated_account = account
            .update(CommonAccountFields {
                updated_at: OffsetDateTime::now_utc(),
                ..common_fields.to_owned()
            })
            .map_err(|_| DatabaseError::UpdateError(database_object))?;
        let updated_at = common_fields
            .updated_at
            .format(&Rfc3339)
            .map_err(|_| DatabaseError::PersistenceError(database_object))?;
        let put = Put::builder()
            .table_name(self.get_table_name().await?)
            .set_item(Some(try_to_item(updated_account, database_object)?))
            // Updates only: a concurrently deleted account must never be recreated.
            .condition_expression("attribute_exists(partition_key) AND (attribute_not_exists(updated_at) OR updated_at = :updated_at)")
            .expression_attribute_values(":updated_at", try_to_attribute_val(updated_at, database_object)?)
            .build()?;
        let items = std::iter::once(TransactWriteItem::builder().put(put).build())
            .chain(receipt)
            .collect();
        match self
            .get_connection()
            .client
            .transact_write_items()
            .set_transact_items(Some(items))
            .send()
            .await
        {
            Ok(_) => Ok(true),
            Err(err) => {
                let service_err = err.into_service_error();
                if let TransactWriteItemsError::TransactionCanceledException(cancelled) =
                    &service_err
                {
                    if cancelled.cancellation_reasons().iter().any(|reason| {
                        matches!(
                            reason.code(),
                            Some("ConditionalCheckFailed" | "TransactionConflict")
                        )
                    }) {
                        return Ok(false);
                    }
                }
                // Do not log request items: they include the commitment and cached body.
                event!(
                    Level::ERROR,
                    "Could not atomically persist account and replay receipt"
                );
                Err(DatabaseError::PersistenceError(database_object))
            }
        }
    }
}
