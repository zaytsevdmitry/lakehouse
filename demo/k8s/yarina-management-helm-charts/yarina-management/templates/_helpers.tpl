{{/*
Expand the name of the chart.
*/}}
{{- define "yarina-management.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
We truncate at 63 chars because some Kubernetes name fields are limited to this (by the DNS naming spec).
If release name contains chart name it will be used as a full name.
*/}}
{{- define "yarina-management.fullname" -}}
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
{{- define "yarina-management.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels
*/}}
{{- define "yarina-management.labels" -}}
helm.sh/chart: {{ include "yarina-management.chart" . }}
{{ include "yarina-management.selectorLabels" . }}
{{- if (required "global.yarinaVersion is required: pass --set global.yarinaVersion=$YARINA_VERSION (see demo/k8s/.env)" (index (default (dict) .Values.global) "yarinaVersion")) }}
app.kubernetes.io/version: {{ (required "global.yarinaVersion is required: pass --set global.yarinaVersion=$YARINA_VERSION (see demo/k8s/.env)" (index (default (dict) .Values.global) "yarinaVersion")) | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Selector labels
*/}}
{{- define "yarina-management.selectorLabels" -}}
app.kubernetes.io/name: {{ include "yarina-management.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
Create the name of the service account to use
*/}}
{{- define "yarina-management.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "yarina-management.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}
