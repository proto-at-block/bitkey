variable "allow_deployment" {
  description = "Whether human operators may deploy ECS services or start legacy WSM build pipelines. Disable in production so deployments go through CI."
  type        = bool
  default     = true
}
