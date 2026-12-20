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

java -version
set -e
set -v
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "${SCRIPT_DIR}/../.env"
export YARINA_VERSION
cd  ../
pwd
mvn clean package install
cd ./docker/yarina
bash ./build.bash
cd ../yarina-spark-aws
bash ./build.bash
cd ../hms
bash ./build.bash
cd ../checkcontainer
bash ./build.bash


docker images | grep yarina | grep "${YARINA_VERSION}"
