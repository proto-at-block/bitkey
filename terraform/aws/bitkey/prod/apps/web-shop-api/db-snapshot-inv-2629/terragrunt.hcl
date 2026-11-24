# Manual snapshot of the web-shop-api database, kept as evidence for INV-2629.
#
# Automated backups only reach back 7 days. A manual snapshot doesn't expire, so this keeps a copy
# of the database for as long as INV-2629 needs it.
#
# It captures the live cluster when Atlantis applies this stack. The snapshot holds customer data;
# delete it once INV-2629 no longer needs it (see the module's prevent_destroy note).

include "root" {
  path = find_in_parent_folders()
}

include "common" {
  path = find_in_parent_folders("common.hcl")
}

terraform {
  source = "${get_path_to_repo_root()}/modules//pieces/rds-cluster-snapshot"
}

inputs = {
  db_cluster_identifier = "web-shop-api"
  snapshot_identifier   = "web-shop-api-inv-2629-20261122"

  tags = {
    Incident = "INV-2629"
  }
}
