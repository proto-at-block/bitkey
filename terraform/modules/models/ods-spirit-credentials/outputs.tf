output "secret_arn" {
  value = aws_secretsmanager_secret.spirit.arn
}

output "kms_key_arn" {
  value = aws_kms_key.aurora_mysql.arn
}
