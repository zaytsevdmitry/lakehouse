/*
 * "Yarina dataset self service" - the services set for managing data changes based on a metadata-driven approach
 * Copyright (C) 2026  Dmitry Zaytsev https://github.com/zaytsevdmitry/yarina
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0.txt
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.yarina.client.rest.spark;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public enum ApplicationStatus {
    WAITING,
    SUBMITTED,
    RUNNING,
    FINISHED,
    FAILED,
    ERROR,
    KILLED,
    UNKNOWN;

    public static final Set<ApplicationStatus> FINAL_STATUSES = Set.of(
            FINISHED,
            KILLED,
            FAILED,
            ERROR
    );
    public static final Set<ApplicationStatus> NEGATIVE_STATUSES = Set.of(KILLED, FAILED , ERROR);
    
    public static final Set<ApplicationStatus> NOT_FINAL_STATUSES = Arrays.stream(values())
            .filter(s -> !FINAL_STATUSES.contains(s))
            .collect(Collectors.toUnmodifiableSet());

    public static final Set<String> FINAL_STATUS_NAMES = FINAL_STATUSES.stream()
            .map(Enum::name)
            .collect(Collectors.toUnmodifiableSet());

    public static final Set<String> NOT_FINAL_STATUS_NAMES = NOT_FINAL_STATUSES.stream()
            .map(Enum::name)
            .collect(Collectors.toUnmodifiableSet());

    public static boolean isFinalStatus(ApplicationStatus status) {
        return status != null && FINAL_STATUSES.contains(status);
    }

    public static boolean isNegativeStatus(ApplicationStatus status) {
        return status != null && NEGATIVE_STATUSES.contains(status);
    }

    public static ApplicationStatus nullSafeValueOf(String name) {
        try {
            return  name == null ? ApplicationStatus.UNKNOWN : ApplicationStatus.valueOf(name);
        } catch (IllegalArgumentException e) {
            return ApplicationStatus.UNKNOWN;
        }
    }


}
