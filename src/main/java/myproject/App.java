package myproject;

import com.pulumi.Pulumi;
import com.pulumi.asset.FileArchive;
import com.pulumi.aws.iam.Role;
import com.pulumi.aws.iam.RoleArgs;
import com.pulumi.aws.iam.RolePolicyAttachment;
import com.pulumi.aws.iam.RolePolicyAttachmentArgs;
import com.pulumi.aws.lambda.Function;
import com.pulumi.aws.lambda.FunctionArgs;
import com.pulumi.aws.lambda.enums.Runtime;
import com.pulumi.aws.lightsail.Bucket;
import com.pulumi.aws.lightsail.BucketArgs;
import com.pulumi.aws.s3.BucketV2;
import com.pulumi.aws.s3.BucketV2Args;
import com.pulumi.aws.s3.inputs.BucketVersioningArgs;
import com.pulumi.aws.ssm.Document;
import com.pulumi.aws.ssm.DocumentArgs;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.io.IOException;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.io.FileOutputStream;
import java.io.File;

public class App {
    public static void main(String[] args) {
        Pulumi.run(ctx -> {

            var lambdaRole = new Role("lambdaRole", RoleArgs.builder()
                    .assumeRolePolicy(
                            "{\n" +
                                    "  \"Version\": \"2012-10-17\",\n" +
                                    "  \"Statement\": [\n" +
                                    "    {\n" +
                                    "      \"Action\": \"sts:AssumeRole\",\n" +
                                    "      \"Principal\": {\n" +
                                    "        \"Service\": \"lambda.amazonaws.com\"\n" +
                                    "      },\n" +
                                    "      \"Effect\": \"Allow\",\n" +
                                    "      \"Sid\": \"\"\n" +
                                    "    }\n" +
                                    "  ]\n" +
                                    "}"
                    )
                    .build());

            new RolePolicyAttachment("lambdaRoleAttachment", RolePolicyAttachmentArgs.builder()
                    .role(lambdaRole.name())
                    .policyArn("arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole")
                    .build());

            var ssmRole = new Role("ssmRole", RoleArgs.builder()
                    .assumeRolePolicy(
                            "{\n" +
                                    "  \"Version\": \"2012-10-17\",\n" +
                                    "  \"Statement\": [\n" +
                                    "    {\n" +
                                    "      \"Action\": \"sts:AssumeRole\",\n" +
                                    "      \"Principal\": {\n" +
                                    "        \"Service\": \"ssm.amazonaws.com\"\n" +
                                    "      },\n" +
                                    "      \"Effect\": \"Allow\",\n" +
                                    "      \"Sid\": \"\"\n" +
                                    "    }\n" +
                                    "  ]\n" +
                                    "}"
                    )
                    .build());

            new RolePolicyAttachment("ssmLambdaRoleAttachment", RolePolicyAttachmentArgs.builder()
                    .role(ssmRole.name())
                    .policyArn("arn:aws:iam::aws:policy/AmazonSSMFullAccess")
                    .build());

            var bucket = new BucketV2("myBucket", BucketV2Args.builder()
                    .bucket("flbc-backup-db")
                    .tags(Map.of(
                            "Environment", "Dev",
                            "Name", "MyBucket"
                    ))
                    .build());

            String lambdaCode = "import boto3\n" +
                    "import json\n" +
                    "import time\n" +
                    "\n" +
                    "ecs_client = boto3.client(\"ecs\")\n" +
                    "ssm_client = boto3.client(\"ssm\")\n" +
                    "\n" +
                    "CLUSTER_NAME = \"Flbc-Staging\"\n" +
                    "SERVICE_NAME = \"flbc-db-service\"\n" +
                    "S3_BUCKET_NAME = \"" + bucket + "\"\n" +                    "\n" +
                    "def get_instance_id():\n" +
                    "    \"\"\"Fetches the EC2 instance ID of the running ECS task.\"\"\"\n" +
                    "    try:\n" +
                    "        response = ecs_client.list_tasks(cluster=CLUSTER_NAME, serviceName=SERVICE_NAME, desiredStatus=\"RUNNING\")\n" +
                    "        task_arns = response.get(\"taskArns\", [])\n" +
                    "\n" +
                    "        if not task_arns:\n" +
                    "            return None\n" +
                    "\n" +
                    "        task_details = ecs_client.describe_tasks(cluster=CLUSTER_NAME, tasks=task_arns)\n" +
                    "\n" +
                    "        for task in task_details.get(\"tasks\", []):\n" +
                    "            container_instance_arn = task[\"containerInstanceArn\"]\n" +
                    "\n" +
                    "            container_instance_details = ecs_client.describe_container_instances(\n" +
                    "                cluster=CLUSTER_NAME,\n" +
                    "                containerInstances=[container_instance_arn]\n" +
                    "            )\n" +
                    "\n" +
                    "            for instance in container_instance_details.get(\"containerInstances\", []):\n" +
                    "                return instance[\"ec2InstanceId\"]  # Return first found instance ID\n" +
                    "\n" +
                    "    except Exception as e:\n" +
                    "        print(f\"Error getting instance ID: {str(e)}\")\n" +
                    "        return None\n" +
                    "\n" +
                    "def lambda_handler(event, context):\n" +
                    "    instance_id = get_instance_id()\n" +
                    "    if not instance_id:\n" +
                    "        return {'statusCode': 404, 'body': 'No running ECS task found.'}\n" +
                    "\n" +
                    "    container_name = event.get('container_name', '')\n" +
                    "    file_name = event.get('file_name', '')\n" +
                    "    db_user = event.get('db_user', '')\n" +
                    "    db_name = event.get('db_name', '')\n" +
                    "\n" +
                    "    if not container_name or not file_name or not db_user or not db_name:\n" +
                    "        return {'statusCode': 400, 'body': 'Missing required parameters: container_name, file_name, db_user, or db_name'}\n" +
                    "\n" +
                    "    commands = [\n" +
                    "       f\"docker exec {container_name} pg_dump -U {db_user} {db_name} > /tmp/{file_name}.sql\",\n" +
                    "        f\"docker exec {container_name} cat /tmp/{file_name}.sql > {file_name}.sql\",\n" +
                    "        f\"aws s3 cp {file_name}.sql s3://{S3_BUCKET_NAME}/{file_name}.sql\"\n" +
                    "    ]\n" +
                    "\n" +
                    "    try:\n" +
                    "        response = ssm_client.send_command(\n" +
                    "            InstanceIds=[instance_id],\n" +
                    "            DocumentName=\"AWS-RunShellScript\",\n" +
                    "            Parameters={'commands': commands},\n" +
                    "            TimeoutSeconds=360\n" +
                    "        )\n" +
                    "\n" +
                    "        command_id = response['Command']['CommandId']\n" +
                    "        print(f\"Command sent successfully. Command ID: {command_id}\")\n" +
                    "        return check_command_status(ssm_client, instance_id, command_id)\n" +
                    "\n" +
                    "    except Exception as e:\n" +
                    "        print(f\"Error executing command: {str(e)}\")\n" +
                    "        return {'statusCode': 500, 'body': f'Error: {str(e)}'}\n" +
                    "\n" +
                    "def check_command_status(ssm_client, instance_id, command_id):\n" +
                    "    \"\"\"Monitors the execution status of the SSM command.\"\"\"\n" +
                    "    max_duration = 60\n" +
                    "    poll_interval = 5\n" +
                    "    start_time = time.time()\n" +
                    "\n" +
                    "    while (time.time() - start_time) < max_duration:\n" +
                    "        time.sleep(poll_interval)\n" +
                    "\n" +
                    "        try:\n" +
                    "            output = ssm_client.get_command_invocation(CommandId=command_id, InstanceId=instance_id)\n" +
                    "            status = output['Status']\n" +
                    "\n" +
                    "            if status == 'Success':\n" +
                    "                return {'statusCode': 200, 'body': f'Command executed successfully: {output.get(\"StandardOutputContent\", \"No output\")}'}\n" +
                    "            elif status in ['Failed', 'Cancelled', 'TimedOut']:\n" +
                    "                return {'statusCode': 500, 'body': f'Command failed: {output.get(\"StandardErrorContent\", \"No error message\")}'}\n" +
                    "        except ssm_client.exceptions.InvocationDoesNotExist as e:\n" +
                    "            print(f\"Invocation error: {str(e)}\")\n" +
                    "            continue\n" +
                    "        except Exception as e:\n" +
                    "            print(f\"Error checking status: {str(e)}\")\n" +
                    "            break\n" +
                    "\n" +
                    "    return {'statusCode': 500, 'body': f'Command execution timed out.'}\n";

            try {
                String zipFilePath = "/tmp/lambda_code.zip";
                try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFilePath))) {
                    File tempFile = new File("/tmp/lambda_code.py");
                    Files.write(tempFile.toPath(), lambdaCode.getBytes());
                    zos.putNextEntry(new ZipEntry(tempFile.getName()));
                    Files.copy(tempFile.toPath(), zos);
                    zos.closeEntry();
                }

                var lambdaFunction = new Function("LambdaForBackupSolution", FunctionArgs.builder()
                        .name("LambdaForBackupSolution")
                        .runtime(Runtime.Python3d9)
                        .handler("lambda_function.lambda_handler")
                        .role(lambdaRole.arn())
                        .code(new FileArchive(zipFilePath))
                        .timeout(60)
                        .build());
//
//                String lambdaArn = lambdaFunction.arn().toString();
//                String runbookContent = "{\n" +
//                        "  \"schemaVersion\": \"0.3\",\n" +
//                        "  \"description\": \"A simple runbook to invoke Lambda function\",\n" +
//                        "  \"mainSteps\": [\n" +
//                        "    {\n" +
//                        "      \"action\": \"aws:invokeLambdaFunction\",\n" +
//                        "      \"name\": \"runLambda\",\n" +
//                        "      \"inputs\": {\n" +
//                        "        \"FunctionName\": \"" + lambdaArn + "\",\n" +
//                        "        \"Payload\": \"{}\"\n" +
//                        "      }\n" +
//                        "    }\n" +
//                        "  ]\n" +
//                        "}";
//
//                // Create the runbook (SSM Document)
//                var runbook = new Document("lambdaInvokeRunbook", DocumentArgs.builder()
//                        .name("MyLambdaInvokeRunbook")  // Name of the runbook
//                        .documentType("Automation")  // Specify document type as Automation
//                        .content(runbookContent)  // Pass the concatenated JSON string here
//                        .build());


                ctx.export("lambdaFunctionName", lambdaFunction.name());

            } catch (IOException e) {
                e.printStackTrace();
            }
        });
    }
}
