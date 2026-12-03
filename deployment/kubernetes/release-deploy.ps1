param(
    [Parameter(Mandatory = $true)][string]$ImageRef,
    [string]$Namespace = "ticketrush",
    [string]$MigrationYamlOverride = ""
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$tagPart = ($ImageRef.Split(":")[-1] -replace '[^a-zA-Z0-9-]', '-').ToLower()
$releaseId = ("{0}-{1}" -f $tagPart, [DateTimeOffset]::UtcNow.ToUnixTimeSeconds())
if ($releaseId.Length -gt 48) { $releaseId = $releaseId.Substring(0, 48) }
$jobName = "ticketrush-migrate-$releaseId"

Write-Output "=== [1/5] Apply Namespace, ConfigMap, Service, Ingress, HPA and verify Secrets ==="
kubectl apply -f (Join-Path $scriptDir "namespace.yaml")
kubectl get secret ticketrush-secrets -n $Namespace | Out-Null
kubectl apply -f (Join-Path $scriptDir "configmap.yaml")
kubectl apply -f (Join-Path $scriptDir "service.yaml")
kubectl apply -f (Join-Path $scriptDir "ingress.yaml")
kubectl apply -f (Join-Path $scriptDir "hpa.yaml")
$netPol = Join-Path $scriptDir "network-policy.yaml"
if (Test-Path $netPol) { kubectl apply -f $netPol }
$monDir = Join-Path (Split-Path -Parent $scriptDir) "monitoring"
$svcMetrics = Join-Path $monDir "service-metrics.yaml"
$svcMonitor = Join-Path $monDir "service-monitor.yaml"
if (Test-Path $svcMetrics) { kubectl apply -f $svcMetrics }
if (Test-Path $svcMonitor) { kubectl apply -f $svcMonitor }

Write-Output "=== [2/5] Launch dedicated Flyway migration Job ($jobName) ==="
$jobTemplatePath = if ($MigrationYamlOverride -ne "") { $MigrationYamlOverride } else { Join-Path $scriptDir "migration-job.yaml" }
$jobYaml = Get-Content -Raw -Path $jobTemplatePath
$jobYaml = $jobYaml -replace "name: ticketrush-migrate", "name: $jobName"
$jobYaml = $jobYaml -replace "image: ghcr\.io/ironmanforever-3000/ticketrush:[^\r\n]+", "image: $ImageRef"
$jobYaml | kubectl apply -f -

Write-Output "=== [3/5] Wait for migration Job completion (abort rollout on failure) ==="
$deadline = [DateTime]::UtcNow.AddSeconds(180)
while ([DateTime]::UtcNow -lt $deadline) {
    $complete = kubectl get job $jobName -n $Namespace -o "jsonpath={.status.conditions[?(@.type=='Complete')].status}" 2>$null
    $failed = kubectl get job $jobName -n $Namespace -o "jsonpath={.status.conditions[?(@.type=='Failed')].status}" 2>$null
    if ($complete -eq "True") {
        Write-Output "Migration Job $jobName completed cleanly."
        break
    }
    if ($failed -eq "True") {
        Write-Output "ERROR: Migration Job $jobName FAILED — stopping rollout before touching Deployments."
        kubectl logs -n $Namespace "job/$jobName" 2>&1
        exit 1
    }
    Start-Sleep -Seconds 2
}
if ($complete -ne "True") {
    Write-Output "ERROR: Timed out waiting for migration Job $jobName — stopping rollout."
    exit 1
}

Write-Output "=== [4/5] Roll out API and Worker Deployments to $ImageRef ==="
kubectl apply -f (Join-Path $scriptDir "deployment.yaml")
kubectl apply -f (Join-Path $scriptDir "deployment-worker.yaml")
kubectl set image -n $Namespace deployment/ticketrush "ticketrush=$ImageRef"
kubectl set image -n $Namespace deployment/ticketrush-worker "ticketrush-worker=$ImageRef"
kubectl rollout status -n $Namespace deployment/ticketrush --timeout=180s
kubectl rollout status -n $Namespace deployment/ticketrush-worker --timeout=180s

Write-Output "=== [5/5] Run live Ingress & in-cluster health smoke checks ==="
$eventsStatus = curl.exe -s --max-time 5 -w "HTTP %{http_code}" http://localhost:8088/api/v1/events -o NUL
Write-Output ("Ingress GET /api/v1/events -> " + $eventsStatus)
kubectl run "smoke-$releaseId" -n $Namespace --rm --attach --restart=Never `
    --image=curlimages/curl:8.12.1 -- `
    sh -c 'set -e; printf "/livez -> "; curl -fsS http://ticketrush/livez; echo; printf "/readyz -> "; curl -fsS http://ticketrush/readyz; echo' 2>&1
kubectl get pods -n $Namespace -o wide
