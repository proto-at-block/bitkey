# The IAM policy document data source runs locally; these plan tests do not call AWS.
provider "aws" {
  region                      = "us-west-2"
  access_key                  = "testing"
  secret_key                  = "testing"
  skip_credentials_validation = true
  skip_requesting_account_id  = true
  skip_metadata_api_check     = true
}

run "production_retains_incident_response_without_deployment" {
  command = plan

  variables {
    allow_deployment = false
  }

  assert {
    condition = length(setintersection(toset(flatten([
      for statement in jsondecode(aws_iam_role_policy.ops.policy).Statement : statement.Action if statement.Effect == "Allow"
      ])), toset([
      "ecs:RegisterTaskDefinition", "ecs:UpdateService", "ecs:StartTask", "ecs:DeregisterTaskDefinition",
      "ecs:RunTask", "iam:PassRole", "codebuild:StartBuild", "codepipeline:StartPipelineExecution",
      "codepipeline:PutJobSuccessResult", "codepipeline:PutJobFailureResult",
    ]))) == 0
    error_message = "Production ops must not retain direct deployment or legacy pipeline execution authority."
  }

  assert {
    condition = alltrue([
      for action in [
        "ecs:DescribeServices", "ecs:DescribeTaskDefinition", "ecs:DescribeTasks", "ecs:ListTasks",
        "ecs:ListTaskDefinitions", "ecs:StopTask", "codebuild:BatchGetBuilds", "codebuild:BatchGetProjects",
        "secretsmanager:PutSecretValue", "s3:PutObject", "dynamodb:DeleteItem",
        ] : contains(flatten([
          for statement in jsondecode(aws_iam_role_policy.ops.policy).Statement : statement.Action if statement.Effect == "Allow"
      ]), action)
    ])
    error_message = "Production ops must retain observation, task stopping, and existing incident response permissions."
  }

  assert {
    condition = contains(flatten([
      for statement in jsondecode(aws_iam_role_policy.ops.policy).Statement : statement.Action if statement.Effect == "Deny"
    ]), "dynamodb:GetItem")
    error_message = "The existing DynamoDB item-read denial must remain intact."
  }
}

run "staging_retains_deployment_by_default" {
  command = plan

  assert {
    condition = alltrue([
      for action in [
        "ecs:RegisterTaskDefinition", "ecs:UpdateService", "ecs:StartTask", "ecs:DeregisterTaskDefinition",
        "iam:PassRole", "codebuild:StartBuild", "codepipeline:StartPipelineExecution",
        "codepipeline:PutJobSuccessResult", "codepipeline:PutJobFailureResult",
        ] : contains(flatten([
          for statement in jsondecode(aws_iam_role_policy.ops.policy).Statement : statement.Action if statement.Effect == "Allow"
      ]), action)
    ])
    error_message = "Staging must retain its existing human deployment permissions by default."
  }
}
