import boto3
import json
import time

ecs_client = boto3.client("ecs")
ssm_client = boto3.client("ssm")

CLUSTER_NAME = "Flbc-Staging"
SERVICE_NAME = "flbc-db-service"
S3_BUCKET_NAME = "my-bucket-3de6f71"

def get_instance_id():
    """Fetches the EC2 instance ID of the running ECS task."""
    try:
        response = ecs_client.list_tasks(cluster=CLUSTER_NAME, serviceName=SERVICE_NAME, desiredStatus="RUNNING")
        task_arns = response.get("taskArns", [])

        if not task_arns:
            return None

        task_details = ecs_client.describe_tasks(cluster=CLUSTER_NAME, tasks=task_arns)

        for task in task_details.get("tasks", []):
            container_instance_arn = task["containerInstanceArn"]

            container_instance_details = ecs_client.describe_container_instances(
                cluster=CLUSTER_NAME,
                containerInstances=[container_instance_arn]
            )

            for instance in container_instance_details.get("containerInstances", []):
                return instance["ec2InstanceId"]  # Return first found instance ID

    except Exception as e:
        print(f"Error getting instance ID: {str(e)}")
        return None

def lambda_handler(event, context):
    instance_id = get_instance_id()
    if not instance_id:
        return {'statusCode': 404, 'body': 'No running ECS task found.'}

    container_name = event.get('container_name', '')
    file_name = event.get('file_name', '')
    db_user = event.get('db_user', '')
    db_name = event.get('db_name', '')

    if not container_name or not file_name or not db_user or not db_name:
        return {'statusCode': 400, 'body': 'Missing required parameters: container_name, file_name, db_user, or db_name'}

    commands = [
       f"docker exec {container_name} pg_dump -U {db_user} {db_name} > /tmp/{file_name}.sql",
        f"docker exec {container_name} cat /tmp/{file_name}.sql > {file_name}.sql",
        f"aws s3 cp {file_name}.sql s3://{S3_BUCKET_NAME}/{file_name}.sql"
    ]

    try:
        response = ssm_client.send_command(
            InstanceIds=[instance_id],
            DocumentName="AWS-RunShellScript",
            Parameters={'commands': commands},
            TimeoutSeconds=360
        )

        command_id = response['Command']['CommandId']
        print(f"Command sent successfully. Command ID: {command_id}")
        return check_command_status(ssm_client, instance_id, command_id)

    except Exception as e:
        print(f"Error executing command: {str(e)}")
        return {'statusCode': 500, 'body': f'Error: {str(e)}'}

def check_command_status(ssm_client, instance_id, command_id):
    """Monitors the execution status of the SSM command."""
    max_duration = 60
    poll_interval = 5
    start_time = time.time()

    while (time.time() - start_time) < max_duration:
        time.sleep(poll_interval)

        try:
            output = ssm_client.get_command_invocation(CommandId=command_id, InstanceId=instance_id)
            status = output['Status']

            if status == 'Success':
                return {'statusCode': 200, 'body': f'Command executed successfully: {output.get("StandardOutputContent", "No output")}'}
            elif status in ['Failed', 'Cancelled', 'TimedOut']:
                return {'statusCode': 500, 'body': f'Command failed: {output.get("StandardErrorContent", "No error message")}'}
        except ssm_client.exceptions.InvocationDoesNotExist as e:
            print(f"Invocation error: {str(e)}")
            continue
        except Exception as e:
            print(f"Error checking status: {str(e)}")
            break

    return {'statusCode': 500, 'body': f'Command execution timed out.'}