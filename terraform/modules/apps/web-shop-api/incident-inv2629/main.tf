# Holds the INV-2629 passcode match result: customer emails and order IDs, written once by the web-shop-api
# `inv2629-passcode-match` deploy oneoff. Only the ops role can read or delete it; the oneoff can only write it.
# Remove this stack once the result has been downloaded and deleted.

data "aws_caller_identity" "this" {}

locals {
  account_id = data.aws_caller_identity.this.account_id
  ops_role   = "arn:aws:iam::${local.account_id}:role/ops"
  # The web-shop-api ECS task role, which the deploy oneoff runs as.
  writer_role = "arn:aws:iam::${local.account_id}:role/web-shop-api"
}

# New buckets already get SSE-S3 and BucketOwnerEnforced by default.
resource "aws_s3_bucket" "results" {
  bucket = "bitkey-inv2629-results-${local.account_id}"
}

resource "aws_s3_bucket_public_access_block" "results" {
  bucket = aws_s3_bucket.results.id

  block_public_acls       = true
  ignore_public_acls      = true
  block_public_policy     = true
  restrict_public_buckets = true
}

# A backstop in case the result is never deleted by hand after it's downloaded.
resource "aws_s3_bucket_lifecycle_configuration" "results" {
  bucket = aws_s3_bucket.results.id

  rule {
    id     = "expire-results"
    status = "Enabled"

    filter {}

    expiration {
      days = 14
    }
  }
}

data "aws_iam_policy_document" "results" {
  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.results.arn, "${aws_s3_bucket.results.arn}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }

  statement {
    sid       = "WriterPut"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.results.arn}/passcode-match/*"]
    principals {
      type        = "AWS"
      identifiers = [local.writer_role]
    }
  }

  # Before scanning, the oneoff lists its prefix to skip if an earlier run already wrote a result. Keys only: listing
  # reveals no customer data, and the deny below still blocks reads.
  statement {
    sid       = "WriterList"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.results.arn]
    principals {
      type        = "AWS"
      identifiers = [local.writer_role]
    }
    condition {
      test     = "StringEquals"
      variable = "s3:prefix"
      values   = ["passcode-match/"]
    }
  }

  # ops already reads and lists through AWS ReadOnlyAccess; it needs delete to clean up after downloading.
  statement {
    sid       = "OpsDelete"
    effect    = "Allow"
    actions   = ["s3:DeleteObject"]
    resources = ["${aws_s3_bucket.results.arn}/*"]
    principals {
      type        = "AWS"
      identifiers = [local.ops_role]
    }
  }

  # The access control. An explicit deny beats any identity policy allow, so no one but ops can read the result, or
  # delete it before ops has downloaded it. aws:PrincipalArn is the role ARN for every session of that role.
  statement {
    sid       = "DenyReadsAndDeletesExceptOps"
    effect    = "Deny"
    actions   = ["s3:GetObject*", "s3:DeleteObject*"]
    resources = ["${aws_s3_bucket.results.arn}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringNotLike"
      variable = "aws:PrincipalArn"
      values   = [local.ops_role]
    }
  }
}

resource "aws_s3_bucket_policy" "results" {
  bucket = aws_s3_bucket.results.id
  policy = data.aws_iam_policy_document.results.json

  depends_on = [aws_s3_bucket_public_access_block.results]
}
