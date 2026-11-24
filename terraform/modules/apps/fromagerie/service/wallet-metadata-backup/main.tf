# Wallet metadata backups (Transaction Notes, Coin Control labels and frozen UTXOs).
#
# f8e stores each backup the app uploads as a new object at v1/{account_id}/{ulid}. When a newer
# backup replaces it, f8e copies the old object onto itself with a new superseded-at metadata value,
# tagged superseded=true, and the lifecycle rule below expires it 30 days later. Account deletion
# removes everything under the account's prefix.
# Contents are already encrypted by the app; SSE-KMS adds a key only the f8e role can use.

data "aws_caller_identity" "this" {}

data "aws_region" "this" {}

# KMS CMK for bucket default encryption

data "aws_iam_policy_document" "cmk" {
  statement {
    effect = "Allow"
    actions = [
      "kms:Decrypt",
      "kms:GenerateDataKey",
    ]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [var.fromagerie_iam_role_arn]
    }
    # Only through S3 in this region, not direct KMS calls.
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["s3.${data.aws_region.this.name}.amazonaws.com"]
    }
    # Only for this bucket. With S3 Bucket Keys the encryption context is the bucket ARN; the
    # object ARN covers a request that turns Bucket Keys off.
    condition {
      test     = "StringLike"
      variable = "kms:EncryptionContext:aws:s3:arn"
      values = [
        "arn:aws:s3:::${var.bucket_name}",
        "arn:aws:s3:::${var.bucket_name}/*",
      ]
    }
  }

  # All key policies need to allow management of the key by some role
  statement {
    effect = "Allow"
    actions = [
      "kms:Create*",
      "kms:Describe*",
      "kms:Enable*",
      "kms:List*",
      "kms:Put*",
      "kms:Update*",
      "kms:Revoke*",
      "kms:Disable*",
      "kms:Get*",
      "kms:Delete*",
      "kms:TagResource",
      "kms:UntagResource",
      "kms:ScheduleKeyDeletion",
      "kms:CancelKeyDeletion",
      "kms:RotateKeyOnDemand"
    ]
    resources = ["*"]
    principals {
      type = "AWS"
      identifiers = [
        "arn:aws:iam::${data.aws_caller_identity.this.account_id}:role/atlantis-terraform",
        "arn:aws:iam::${data.aws_caller_identity.this.account_id}:role/admin"
      ]
    }
  }
}

# Destroying the key makes every backup unreadable, and the bucket can't protect it: force_destroy
# only stops a non-empty bucket being deleted. prevent_destroy can't depend on a variable, so the
# shared environments get a protected key and named stacks a disposable one.

locals {
  is_shared_environment = var.namespace == "default"
  cmk                   = one(concat(aws_kms_key.protected[*], aws_kms_key.disposable[*]))
}

resource "aws_kms_key" "protected" {
  count = local.is_shared_environment ? 1 : 0

  description             = "CMK for the wallet metadata backup bucket"
  key_usage               = "ENCRYPT_DECRYPT"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  policy                  = data.aws_iam_policy_document.cmk.json

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_kms_key" "disposable" {
  count = local.is_shared_environment ? 0 : 1

  description             = "CMK for the wallet metadata backup bucket"
  key_usage               = "ENCRYPT_DECRYPT"
  enable_key_rotation     = true
  deletion_window_in_days = 7
  policy                  = data.aws_iam_policy_document.cmk.json
}

resource "aws_kms_alias" "cmk" {
  name          = "alias/${var.bucket_name}"
  target_key_id = local.cmk.key_id
}

# Bucket

module "bucket" {
  source = "git::https://github.com/terraform-aws-modules/terraform-aws-s3-bucket//?ref=3a1c80b29fdf8fc682d2749456ec36ecbaf4ce14"
  // Tag v4.1.0

  bucket = var.bucket_name
  # Named stacks are torn down with their backups; the shared environments never are.
  force_destroy = !local.is_shared_environment

  # Public access is blocked by the module defaults. Disable ACLs too.
  control_object_ownership = true
  object_ownership         = "BucketOwnerEnforced"

  attach_deny_insecure_transport_policy = true

  # No versioning: objects are never overwritten, and deletes must be final (account deletion).
  # Leave versioning unset rather than disabled. The module would otherwise suspend it, and deletes
  # in a suspended bucket leave delete markers whose keys contain the account ID.

  server_side_encryption_configuration = {
    rule = {
      bucket_key_enabled = true
      apply_server_side_encryption_by_default = {
        sse_algorithm     = "aws:kms"
        kms_master_key_id = local.cmk.arn
      }
    }
  }

  # Expiration counts from object creation, and tagging doesn't reset it. So f8e supersedes an
  # object by copying it onto itself with the tag, which makes the 30 days start then. The copy must
  # change the metadata (a new superseded-at value with MetadataDirective=REPLACE): S3 rejects a
  # copy onto the same key that only changes tags with InvalidRequest.
  lifecycle_rule = [
    {
      id      = "expire-superseded-backups"
      enabled = true
      filter = {
        tags = {
          superseded = "true"
        }
      }
      expiration = {
        days = var.superseded_retention_days
      }
    },
    {
      id                                     = "abort-incomplete-multipart-uploads"
      enabled                                = true
      abort_incomplete_multipart_upload_days = 1
    },
  ]
}

# Fromagerie role policy

data "aws_iam_policy_document" "fromagerie" {
  statement {
    effect = "Allow"
    actions = [
      "s3:PutObject",
      "s3:GetObject",
      "s3:DeleteObject",
      "s3:PutObjectTagging",
      "s3:GetObjectTagging",
    ]
    resources = ["${module.bucket.s3_bucket_arn}/*"]
  }

  # Needed to list objects (account deletion and the orphan reconciler), and so GetObject on a
  # missing key returns 404 rather than 403, which lets f8e tell "no backup" apart from an error.
  statement {
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [module.bucket.s3_bucket_arn]
  }

  statement {
    effect = "Allow"
    actions = [
      "kms:Decrypt",
      "kms:GenerateDataKey",
    ]
    resources = [local.cmk.arn]
  }
}

resource "aws_iam_role_policy" "fromagerie" {
  name   = "wallet-metadata-backup"
  role   = var.fromagerie_iam_role_name
  policy = data.aws_iam_policy_document.fromagerie.json
}
