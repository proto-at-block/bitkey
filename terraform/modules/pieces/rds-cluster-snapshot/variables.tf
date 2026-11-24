variable "db_cluster_identifier" {
  type        = string
  description = "Identifier of the Aurora cluster to snapshot"
}

variable "snapshot_identifier" {
  type        = string
  description = "Identifier for the manual cluster snapshot"
}

variable "tags" {
  type        = map(string)
  description = "Tags to add to the snapshot"
  default     = {}
}
