{{/*
Expand the name of the chart.
*/}}
{{- define "yarina-task-proxy4spark.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
We truncate at 63 chars because some Kubernetes name fields are limited to this (by the DNS naming spec).
If release name contains chart name it will be used as a full name.
*/}}
{{- define "yarina-task-proxy4spark.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Create chart name and version as used by the chart label.
*/}}
{{- define "yarina-task-proxy4spark.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels
*/}}
{{- define "yarina-task-proxy4spark.labels" -}}
helm.sh/chart: {{ include "yarina-task-proxy4spark.chart" . }}
{{ include "yarina-task-proxy4spark.selectorLabels" . }}
{{- if (required "global.yarinaVersion is required: pass --set global.yarinaVersion=$YARINA_VERSION (see demo/k8s/.env)" (index (default (dict) .Values.global) "yarinaVersion")) }}
app.kubernetes.io/version: {{ (required "global.yarinaVersion is required: pass --set global.yarinaVersion=$YARINA_VERSION (see demo/k8s/.env)" (index (default (dict) .Values.global) "yarinaVersion")) | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Selector labels
*/}}
{{- define "yarina-task-proxy4spark.selectorLabels" -}}
app.kubernetes.io/name: {{ include "yarina-task-proxy4spark.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}
