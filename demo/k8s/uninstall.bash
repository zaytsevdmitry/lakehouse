#!/usr/bin/env bash
# "Yarina dataset self service" - the services set for managing data changes based on a metadata-driven approach
# Copyright (C) 2026  Dmitry Zaytsev https://github.com/zaytsevdmitry/yarina
# 
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
# 
#     https://www.apache.org/licenses/LICENSE-2.0.txt
# 
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "${SCRIPT_DIR}/../../.env"
export YARINA_VERSION

ps aux |grep kubectl |grep port-forward| grep  ' -n yarina-management'| awk '{print $2}'| xargs -r kill -9
# Stop sending tasks
kubectl scale deployment/yarina-management-task-executor-service --replicas=0 -n yarina-management
kubectl get pods -n yarina-management
kubectl get pod -n yarina-management -o name | grep 'exec-' |xargs -r kubectl -n yarina-management delete
kubectl get pod -n yarina-management -o name | grep '/task' | xargs -r kubectl delete -n yarina-management
helm uninstall yarina-release -n yarina-management
kubectl get pv|grep yarina-management |awk '{print $1}'| xargs kubectl delete pv
kubectl get pv | grep -E 'postgres|minio|yarina-management' | awk '{print $1}' | xargs -r kubectl delete pv
kubectl get crd | grep -E 'postgres|minio|acid'
kubectl delete namespace yarina-management
kubectl get pods -A
#остатки
minikube ssh "ls -la /tmp/hostpath-provisioner/ && sudo rm -rf /tmp/hostpath-provisioner/yarina-management && ls -la /tmp/hostpath-provisioner/"

