// Credentials for the `spirit` MySQL user that SchemaBot's data plane (tern-ski) uses to read and
// change the schema of this account's Aurora MySQL databases. tern-ski assumes the
// `tern-ski-assumed` role in this account, reads the secret below by name, and may only decrypt it
// through a key carrying the `alias/ods/rds/aurora-mysql` alias. The names are fixed for that reason.
//
// Terraform creates the secret with a placeholder value and never reads or writes the password
// afterwards, so the password is not in Terraform state. It is set when the `spirit` user is created
// on each cluster, in one sitting so the two cannot drift apart:
//
//   1. Generate a password.
//   2. Write `{"username":"spirit","password":"<password>"}` to the secret with
//      `aws secretsmanager put-secret-value` as the `ops` role, which makes it the AWSCURRENT
//      version.
//   3. Create the `spirit` user on the cluster with that password and the grants the data plane needs.
//
// The placeholder version carries the TERRAFORM label, so it survives that write and the plan stays
// clean.

resource "aws_kms_key" "aurora_mysql" {
  description         = "Encrypts ODS Aurora MySQL credentials read by SchemaBot's data plane"
  enable_key_rotation = true
  // Outlasts the secret's recovery window, so a restored secret can still be decrypted.
  deletion_window_in_days = 30
}

resource "aws_kms_alias" "aurora_mysql" {
  name          = "alias/ods/rds/aurora-mysql"
  target_key_id = aws_kms_key.aurora_mysql.key_id
}

resource "aws_secretsmanager_secret" "spirit" {
  name                    = "ods-rds-spirit-password"
  description             = "MySQL credentials for the spirit user used by SchemaBot's data plane"
  kms_key_id              = aws_kms_key.aurora_mysql.arn
  recovery_window_in_days = 14

  tags = {
    operator = "ods"
  }
}

resource "aws_secretsmanager_secret_version" "spirit" {
  secret_id = aws_secretsmanager_secret.spirit.id
  secret_string = jsonencode({
    username = "spirit"
    password = "placeholder-until-the-spirit-user-is-created"
  })

  version_stages = ["TERRAFORM"]

  lifecycle {
    ignore_changes = [
      secret_string,
      version_stages,
    ]
  }
}
