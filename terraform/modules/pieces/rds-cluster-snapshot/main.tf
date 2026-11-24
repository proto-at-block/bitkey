# A manual Aurora cluster snapshot. Unlike automated backups, it doesn't expire with the cluster's
# backup retention period.
resource "aws_db_cluster_snapshot" "this" {
  db_cluster_identifier          = var.db_cluster_identifier
  db_cluster_snapshot_identifier = var.snapshot_identifier
  tags                           = var.tags

  lifecycle {
    # Snapshots made with this module are usually kept as evidence. Removing the stack must not
    # delete them; to keep the snapshot when the stack goes away, `terraform state rm` it first.
    prevent_destroy = true
  }
}

output "db_cluster_snapshot_arn" {
  value = aws_db_cluster_snapshot.this.db_cluster_snapshot_arn
}
