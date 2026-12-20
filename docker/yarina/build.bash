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


set -e
set -v
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "${SCRIPT_DIR}/../../.env"
export YARINA_VERSION
pwd
mkdir -p ./opt
export CODE_ROOT="../.."
for app in \
  "yarina-scheduler-svc" \
  "yarina-cli" \
  "yarina-config-svc" \
  "yarina-task-executor-svc" \
  "yarina-state-svc" \
  "yarina-ui-svc"
do
  echo "Coping files $CODE_ROOT/$app/target/$app-${YARINA_VERSION}-jar-with-dependencies.jar"
  cp -f $CODE_ROOT/$app/target/$app-${YARINA_VERSION}-jar-with-dependencies.jar ./opt/
done

docker build -t yarina:"${YARINA_VERSION}" ./
docker images | grep yarina
rm -rf ./opt
