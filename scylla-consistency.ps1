<#
.SYNOPSIS
  Эксперимент A — сравнение уровней согласованности QUORUM vs ALL.

.DESCRIPTION
  Равные сценарии для записи и чтения:
    - OpCount индивидуальных HTTP-запросов на запись (по 1 событию)
    - OpCount индивидуальных HTTP-запросов на чтение (по 1 странице)
    - Для каждого прогона создаётся свежий Event с полями (title/author/...)
  Метрики: throughput, average latency, p95 latency, availability
  для записи и чтения ОТДЕЛЬНО.
#>

param(
    [string]$BaseUrl    = "http://localhost:8081",
    [string]$Username   = "admin",
    [string]$Password   = "admin123",
    [int]$OpCount       = 200,
    [int]$Runs          = 5,
    [int]$PageSize      = 20,
    [string]$Output     = "consistency-results.csv",
    [string]$SummaryOut = "consistency-summary.csv"
)

$ErrorActionPreference = "Stop"

# ============================================================
# Helpers
# ============================================================

function Wait-ClusterUp {
    param([int]$TimeoutSec = 120)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $status = docker exec library-scylla1 nodetool status 2>&1
        $unCount = ([regex]::Matches($status, "\bUN\b")).Count
        if ($unCount -ge 3) { return }
        Start-Sleep -Seconds 3
    }
    throw "Cluster not ready: expected 3 x UN within $TimeoutSec sec"
}

function Get-AuthHeader {
    $pair  = "$Username`:$Password"
    $token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))
    return @{ Authorization = "Basic $token" }
}

function New-TestEvent {
    param([string]$Label)
    $body = @{
        title           = "Consistency Test Book [$Label]"
        description     = "Test book for QUORUM vs ALL experiment"
        author          = "Test Author"
        category        = "Fiction"
        availableCopies = 10
        rating          = 4.5
        genres          = @("novel", "test")
        type            = "book"
    } | ConvertTo-Json

    $resp = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/events" `
        -Headers $headers -Body $body -ContentType "application/json"
    return $resp.id
}

function Get-Stats {
    param([System.Collections.Generic.List[double]]$Latencies)
    if ($Latencies.Count -eq 0) { return @{ Avg = 0.0; P95 = 0.0 } }
    $sorted = @($Latencies | Sort-Object)
    $avg = ($Latencies | Measure-Object -Average).Average
    $idx = [Math]::Ceiling(0.95 * $sorted.Count) - 1
    $p95 = $sorted[[Math]::Max(0, $idx)]
    return @{ Avg = [double]$avg; P95 = [double]$p95 }
}

function Invoke-ManyRequests {
    param(
        [string]$Method,
        [string]$Url,
        [int]$Count,
        [int]$TimeoutSec = 20
    )
    $latencies = [System.Collections.Generic.List[double]]::new()
    $success = 0
    $errors = 0
    $totalSw = [System.Diagnostics.Stopwatch]::StartNew()
    for ($i = 0; $i -lt $Count; $i++) {
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            Invoke-RestMethod -Method $Method -Uri $Url -Headers $headers -TimeoutSec $TimeoutSec | Out-Null
            $sw.Stop()
            $latencies.Add($sw.Elapsed.TotalMilliseconds)
            $success++
        } catch {
            $sw.Stop()
            $errors++
        }
    }
    $totalSw.Stop()
    $elapsed = [Math]::Round($totalSw.Elapsed.TotalSeconds, 3)
    $stats = Get-Stats $latencies
    return [pscustomobject]@{
        Success      = $success
        Errors       = $errors
        ElapsedSec   = $elapsed
        Throughput   = if ($elapsed -gt 0) { [Math]::Round($success / $elapsed, 2) } else { 0 }
        AvgMs        = [Math]::Round($stats.Avg, 3)
        P95Ms        = [Math]::Round($stats.P95, 3)
        Availability = [Math]::Round(100.0 * $success / $Count, 2)
    }
}

# ============================================================
# 0. Preflight
# ============================================================

Write-Host "=== Preflight ===" -ForegroundColor Cyan
Wait-ClusterUp
Write-Host "Cluster: 3 x UN - OK" -ForegroundColor Green

$headers = Get-AuthHeader
$health  = Invoke-RestMethod -Uri "$BaseUrl/api/action-history/health" -Headers $headers
if (-not $health.scyllaAvailable) { throw "Application says scyllaAvailable=false." }
Write-Host "App health: scyllaAvailable=true - OK" -ForegroundColor Green

# ============================================================
# 1. Warm-up on throwaway object
# ============================================================

Write-Host "=== Warm-up ===" -ForegroundColor Cyan
$warmObjId = New-TestEvent -Label "warmup"
$warmFrom  = (Get-Date).AddDays(-1).ToUniversalTime().ToString("yyyy-MM-dd")
$warmTo    = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd")
$warmReadUrl  = "$BaseUrl/api/action-history/object/$warmObjId" +
                "?from=${warmFrom}T00:00:00Z&to=${warmTo}T23:59:59Z&page=0&size=$PageSize"
$warmWriteUrl = "$BaseUrl/api/action-history/benchmark?objectId=$warmObjId&count=1"

$warmIters = [Math]::Max(1, [int]($OpCount / 10))
for ($i = 0; $i -lt $warmIters; $i++) {
    try { Invoke-RestMethod -Method Post -Uri $warmWriteUrl -Headers $headers -TimeoutSec 10 | Out-Null } catch {}
    try { Invoke-RestMethod -Method Get  -Uri $warmReadUrl  -Headers $headers -TimeoutSec 10 | Out-Null } catch {}
}
Write-Host "Warm-up done ($warmIters iters)" -ForegroundColor Green

# ============================================================
# 2. Run for one consistency level
# ============================================================

function Run-ForConsistency {
    param([string]$Consistency)

    Write-Host ""
    Write-Host "=== Consistency: $Consistency ===" -ForegroundColor Yellow
    $results = @()

    for ($run = 1; $run -le $Runs; $run++) {
        Write-Host "  run $run/$Runs" -ForegroundColor Gray

        # --- Fresh Event per run ---
        $label = "$Consistency-run$run"
        $objId = New-TestEvent -Label $label
        Write-Host "    Object: $objId" -ForegroundColor DarkGray

        # --- URLs ---
        $from = (Get-Date).AddDays(-1).ToUniversalTime().ToString("yyyy-MM-dd")
        $to   = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd")
        $readUrl  = "$BaseUrl/api/action-history/object/$objId" +
                    "?from=${from}T00:00:00Z&to=${to}T23:59:59Z&page=0&size=$PageSize"
        $writeUrl = "$BaseUrl/api/action-history/benchmark?objectId=$objId&count=1"

        # --- WRITE: OpCount individual requests ---
        Write-Host "    Writing $OpCount events..." -NoNewline
        $w = Invoke-ManyRequests -Method "Post" -Url $writeUrl -Count $OpCount
        Write-Host " $($w.Throughput)/s, avg=$($w.AvgMs)ms, p95=$($w.P95Ms)ms" -ForegroundColor Gray

        # --- READ: OpCount individual requests ---
        Write-Host "    Reading $OpCount times..." -NoNewline
        $r = Invoke-ManyRequests -Method "Get" -Url $readUrl -Count $OpCount
        Write-Host " $($r.Throughput)/s, avg=$($r.AvgMs)ms, p95=$($r.P95Ms)ms" -ForegroundColor Gray

        $results += [pscustomobject]@{
            Timestamp       = (Get-Date).ToString("s")
            Consistency     = $Consistency
            Run             = $run
            ObjectId        = $objId
            OpCount         = $OpCount
            PageSize        = $PageSize
            WriteSuccess    = $w.Success
            WriteErrors     = $w.Errors
            WriteElapsedSec = $w.ElapsedSec
            WriteThroughput = $w.Throughput
            WriteAvgMs      = $w.AvgMs
            WriteP95Ms      = $w.P95Ms
            WriteAvailPct   = $w.Availability
            ReadSuccess     = $r.Success
            ReadErrors      = $r.Errors
            ReadElapsedSec  = $r.ElapsedSec
            ReadThroughput  = $r.Throughput
            ReadAvgMs       = $r.AvgMs
            ReadP95Ms       = $r.P95Ms
            ReadAvailPct    = $r.Availability
        }
    }
    return $results
}

# ============================================================
# 3. Main flow
# ============================================================

$all = @()
$all += Run-ForConsistency -Consistency "QUORUM"

Write-Host ""
Write-Host "!!! Restart app with SCYLLA_CONSISTENCY=ALL !!!" -ForegroundColor Magenta
Write-Host "    1) docker-compose.yml: SCYLLA_CONSISTENCY: QUORUM -> ALL"
Write-Host "    2) docker compose up -d app"
Write-Host "    3) Дождитесь 'Started LibraryEventApplication' (docker logs -f library-app)"
Write-Host "    4) Нажмите Enter здесь..." -ForegroundColor Magenta
Read-Host | Out-Null

$deadline = (Get-Date).AddSeconds(180)
while ((Get-Date) -lt $deadline) {
    try {
        $h = Invoke-RestMethod -Uri "$BaseUrl/api/action-history/health" -Headers $headers -TimeoutSec 5
        if ($h.scyllaAvailable) { break }
    } catch { Start-Sleep -Seconds 3 }
}

$all += Run-ForConsistency -Consistency "ALL"

# ============================================================
# 4. Save CSV + summary
# ============================================================

$all | Export-Csv -Path $Output -NoTypeInformation -Encoding UTF8

$summary = $all | Group-Object Consistency | ForEach-Object {
    $rows = $_.Group
    [pscustomobject]@{
        Consistency     = $_.Name
        Runs            = $rows.Count
        WriteThroughput = [Math]::Round(($rows | Measure-Object WriteThroughput -Average).Average, 2)
        WriteAvgMs      = [Math]::Round(($rows | Measure-Object WriteAvgMs      -Average).Average, 2)
        WriteP95Ms      = [Math]::Round(($rows | Measure-Object WriteP95Ms      -Average).Average, 2)
        WriteAvailPct   = [Math]::Round(($rows | Measure-Object WriteAvailPct   -Average).Average, 2)
        ReadThroughput  = [Math]::Round(($rows | Measure-Object ReadThroughput  -Average).Average, 2)
        ReadAvgMs       = [Math]::Round(($rows | Measure-Object ReadAvgMs       -Average).Average, 2)
        ReadP95Ms       = [Math]::Round(($rows | Measure-Object ReadP95Ms       -Average).Average, 2)
        ReadAvailPct    = [Math]::Round(($rows | Measure-Object ReadAvailPct    -Average).Average, 2)
    }
}
$summary | Export-Csv -Path $SummaryOut -NoTypeInformation -Encoding UTF8

Write-Host ""
Write-Host "=== Detail: $Output ===" -ForegroundColor Green
$all | Format-Table Consistency, Run, WriteThroughput, WriteAvgMs, WriteP95Ms, WriteAvailPct, ReadThroughput, ReadAvgMs, ReadP95Ms, ReadAvailPct -AutoSize

Write-Host ""
Write-Host "=== Summary (avg across $Runs runs): $SummaryOut ===" -ForegroundColor Green
$summary | Format-Table -AutoSize