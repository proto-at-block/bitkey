locals {
  registry_iam_user = "arn:aws:iam::126538033683:user/awsportal-production"
}

resource "aws_iam_role" "iam_role" {
  name        = "ops"
  description = "Ops role for human access"

  assume_role_policy = data.aws_iam_policy_document.registry_assume_role_policy.json
}

data "aws_iam_policy_document" "registry_assume_role_policy" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = [local.registry_iam_user]
    }
  }
}

resource "aws_iam_role_policy_attachment" "read_only" {
  role       = aws_iam_role.iam_role.name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

resource "aws_iam_role_policy" "ops" {
  role   = aws_iam_role.iam_role.name
  policy = data.aws_iam_policy_document.ops.json
}

data "aws_iam_policy_document" "ops" {
  // Allow updating secretsmanager secret values, but NOT reading them
  statement {
    effect = "Allow"
    actions = [
      "secretsmanager:CreateSecret",
      "secretsmanager:PutSecretValue",
      "secretsmanager:UpdateSecret",
      "secretsmanager:UpdateSecretVersionStage",
    ]
    resources = ["*"]
  }

  // Allow writing the SchemaBot spirit credentials (models/ods-spirit-credentials), whose secret is
  // encrypted with a customer managed key rather than the default Secrets Manager key. Only
  // through Secrets Manager, so this still does NOT allow reading them
  statement {
    effect = "Allow"
    actions = [
      "kms:Decrypt",
      "kms:GenerateDataKey",
    ]
    resources = ["*"]
    condition {
      test     = "ForAnyValue:StringEquals"
      variable = "kms:ResourceAliases"
      values   = ["alias/ods/rds/aurora-mysql"]
    }
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = ["secretsmanager.us-west-2.amazonaws.com"]
    }
  }

  // Allow to write to user balance histogram S3 bucket
  statement {
    effect = "Allow"
    actions = [
      "s3:PutObject",
    ]
    resources = [
      "arn:aws:s3:::bitkey-fromagerie-user-balance-histogram-data-*/*",
    ]
  }

  // Allow reading the partnerships and web secrets
  statement {
    effect = "Allow"
    actions = [
      "secretsmanager:GetSecretValue",
      "secretsmanager:DescribeSecret",
    ]
    resources = [
      "arn:aws:secretsmanager:*:*:secret:fromagerie-api/partnerships/*",
      "arn:aws:secretsmanager:*:*:secret:web-*",
    ]
  }

  // Keep incident observation and the ability to stop a task without deployment authority.
  statement {
    effect = "Allow"
    actions = concat([
      "ecs:DescribeServices",
      "ecs:DescribeTaskDefinition",
      "ecs:DescribeTasks",
      "ecs:ListTasks",
      "ecs:ListTaskDefinitions",
      "ecs:StopTask",
      ], var.allow_deployment ? [
      "ecs:DeregisterTaskDefinition",
      "ecs:RegisterTaskDefinition",
      "ecs:StartTask",
      "ecs:UpdateService",
      "iam:PassRole",
    ] : [])
    resources = ["*"]
  }

  // Retain visibility into historical WSM builds.
  statement {
    effect = "Allow"
    actions = concat([
      "codebuild:BatchGetBuilds",
      "codebuild:BatchGetProjects",
      ], var.allow_deployment ? [
      "codebuild:StartBuild",
      "iam:PassRole",
      "codepipeline:StartPipelineExecution",
      "codepipeline:PutJobSuccessResult",
      "codepipeline:PutJobFailureResult",
    ] : [])
    resources = ["*"]
  }

  // DO NOT allow reading DynamoDB table items for our services
  statement {
    effect = "Deny"
    actions = [
      "dynamodb:BatchGetItem",
      "dynamodb:ConditionCheckItem",
      "dynamodb:GetItem",
      "dynamodb:GetRecords",
      "dynamodb:PartiQLSelect",
      "dynamodb:Query",
      "dynamodb:Scan"
    ]
    resources = ["*"]
  }

  // Allow deleting items from the terraform-locks table to release terraform
  // locks when terraform doesn't shut down cleanly
  statement {
    effect = "Allow"
    actions = [
      "dynamodb:DeleteItem",
    ]
    resources = ["arn:aws:dynamodb:*:*:table/terraform-locks"]
  }
}
