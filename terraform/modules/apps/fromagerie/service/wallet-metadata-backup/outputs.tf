output "bucket_name" {
  value = module.bucket.s3_bucket_id
}

output "kms_key_arn" {
  value = local.cmk.arn
}
