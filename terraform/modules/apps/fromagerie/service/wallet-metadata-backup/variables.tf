variable "namespace" {
  type        = string
  description = "The namespace for the service"
}

variable "bucket_name" {
  type        = string
  description = "The name of the wallet metadata backup bucket"
}

variable "superseded_retention_days" {
  type        = number
  description = "Days to keep a backup object after f8e supersedes it"
  default     = 30
}

variable "fromagerie_iam_role_arn" {
  type        = string
  description = "The arn of the Fromagerie iam role"
}

variable "fromagerie_iam_role_name" {
  type        = string
  description = "The name of the Fromagerie iam role"
}
