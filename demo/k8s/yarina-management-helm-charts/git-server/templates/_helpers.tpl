{{/*
Expand the name of the chart.
*/}}
{{- define "git-server.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
We truncate at 63 chars because some Kubernetes name fields are limited to this (by the DNS naming spec).
If release name contains chart name it will be used as a full name.
*/}}
{{- define "git-server.fullname" -}}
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
{{- define "git-server.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels
*/}}
{{- define "git-server.labels" -}}
helm.sh/chart: {{ include "git-server.chart" . }}
{{ include "git-server.selectorLabels" . }}
{{- if (required "global.yarinaVersion is required: pass --set global.yarinaVersion=$YARINA_VERSION (see demo/k8s/.env)" (index (default (dict) .Values.global) "yarinaVersion")) }}
app.kubernetes.io/version: {{ (required "global.yarinaVersion is required: pass --set global.yarinaVersion=$YARINA_VERSION (see demo/k8s/.env)" (index (default (dict) .Values.global) "yarinaVersion")) | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Selector labels
*/}}
{{- define "git-server.selectorLabels" -}}
app.kubernetes.io/name: {{ include "git-server.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}
