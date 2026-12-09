{{/*
why: a shared label block keeps the app label consistent across every resource
so Prometheus ServiceMonitor (phase 2) and kubectl selectors agree.
*/}}
{{- define "payment-api.labels" -}}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version | replace "+" "_" }}
app.kubernetes.io/name: payment-api
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{- define "payment-api.selectorLabels" -}}
app.kubernetes.io/name: payment-api
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{- define "payment-api.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}
