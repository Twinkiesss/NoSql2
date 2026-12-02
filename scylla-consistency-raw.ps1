<#
.SYNOPSIS
  Эксперимент A (raw) — QUORUM vs ALL на ЧИСТОЙ Scylla через Python driver.
  В summary — МЕДИАНА по прогонам (устойчива к выбросам).
#>

param(
    [string]$Container   = "library-scylla1",
    [int]$OpCount        = 200,
    [int]$Runs           = 30,
    [string]$Output      = "consistency-results-2.csv",
    [string]$SummaryOut  = "consistency-summary-2.csv"
)

$ErrorActionPreference = "Continue"
$scriptPath = Join-Path $PSScriptRoot "scylla-consistency.py"

if (-not (Test-Path $scriptPath)) {
    throw "scylla-consistency.py not found at $scriptPath"
}

# ============================================================
# Helpers
# ============================================================

function Get-Median {
    param($Values)
    $arr = @($Values | ForEach-Object { [double]$_ } | Sort-Object)
    if ($arr.Count -eq 0) { return 0.0 }
    $mid = [int][Math]::Floor($arr.Count / 2)
    if ($arr.Count % 2 -eq 1) { return [double]$arr[$mid] }
    return ([double]$arr[$mid - 1] + [double]$arr[$mid]) / 2.0
}

function Get-Average {
    param($Values)
    $arr = @($Values | ForEach-Object { [double]$_ })
    if ($arr.Count -eq 0) { return 0.0 }
    return ($arr | Measure-Object -Average).Average
}

# ============================================================
# 1. Preflight
# ============================================================

Write-Host "=== Preflight ===" -ForegroundColor Cyan
$status = docker exec $Container nodetool status 2>&1
$unCount = ([regex]::Matches($status, "\bUN\b")).Count
if ($unCount -lt 3) { throw "Cluster not ready: expected 3 x UN, got $unCount" }
Write-Host "Cluster: 3 x UN - OK" -ForegroundColor Green

docker cp $scriptPath "${Container}:/tmp/scylla-consistency.py" | Out-Null
Write-Host "Copied scylla-consistency.py to ${Container}:/tmp/" -ForegroundColor Green

# ============================================================
# 2. Run for one CL
# ============================================================

function Run-ForConsistency {
    param([string]$Consistency)
    Write-Host ""
    Write-Host "=== Consistency: $Consistency ===" -ForegroundColor Yellow
    $results = @()

    for ($run = 1; $run -le $Runs; $run++) {
        Write-Host "  run $run/$Runs ..." -NoNewline

        $stdoutFile = [System.IO.Path]::GetTempFileName()
        $stderrFile = [System.IO.Path]::GetTempFileName()
        try {
            $proc = Start-Process -FilePath "docker" `
                -ArgumentList @("exec", $Container, "python3", "/tmp/scylla-consistency.py",
                                "--consistency", $Consistency, "--op-count", $OpCount) `
                -NoNewWindow -Wait -PassThru `
                -RedirectStandardOutput $stdoutFile `
                -RedirectStandardError  $stderrFile

            $stdout = Get-Content $stdoutFile -Raw
            $stderr = Get-Content $stderrFile -Raw

            if ($proc.ExitCode -ne 0) {
                Write-Host ""
                Write-Host "python3 failed (exit=$($proc.ExitCode))" -ForegroundColor Red
                Write-Host "STDOUT: $stdout" -ForegroundColor DarkRed
                Write-Host "STDERR: $stderr" -ForegroundColor DarkRed
                throw "python3 scylla-consistency.py failed"
            }

            $trimmed = ($stdout -as [string]).Trim()
            if ([string]::IsNullOrWhiteSpace($trimmed)) {
                Write-Host ""
                Write-Host "Empty stdout. STDERR: $stderr" -ForegroundColor Red
                throw "Empty stdout"
            }

            $r = $trimmed | ConvertFrom-Json

            $results += [pscustomobject]@{
                Timestamp       = (Get-Date).ToString("s")
                Consistency     = $r.consistency
                Run             = $run
                ObjectId        = $r.object_id
                ObjectHash      = $r.object_hash
                BucketDate      = $r.bucket_date
                OpCount         = $r.op_count
                WriteSuccess    = $r.write.success
                WriteErrors     = $r.write.errors
                WriteElapsedSec = $r.write.elapsed_sec
                WriteThroughput = $r.write.throughput
                WriteAvgMs      = $r.write.avg_ms
                WriteP95Ms      = $r.write.p95_ms
                WriteAvailPct   = $r.write.availability
                ReadSuccess     = $r.read.success
                ReadErrors      = $r.read.errors
                ReadElapsedSec  = $r.read.elapsed_sec
                ReadThroughput  = $r.read.throughput
                ReadAvgMs       = $r.read.avg_ms
                ReadP95Ms       = $r.read.p95_ms
                ReadAvailPct    = $r.read.availability
            }

            Write-Host (" W={0}/s (avg={1}ms, p95={2}ms) | R={3}/s (avg={4}ms, p95={5}ms)" -f `
                $r.write.throughput, $r.write.avg_ms, $r.write.p95_ms, `
                $r.read.throughput,  $r.read.avg_ms,  $r.read.p95_ms) -ForegroundColor Gray
        }
        finally {
            Remove-Item $stdoutFile -ErrorAction SilentlyContinue
            Remove-Item $stderrFile -ErrorAction SilentlyContinue
        }
    }
    return $results
}

# ============================================================
# 3. Main
# ============================================================

$all = @()
$all += Run-ForConsistency -Consistency "QUORUM"
$all += Run-ForConsistency -Consistency "ALL"

# ============================================================
# 4. CSV + summary (median)
# ============================================================

$all | Export-Csv -Path $Output -NoTypeInformation -Encoding UTF8

$summary = $all | Group-Object Consistency | ForEach-Object {
    $g = $_.Group
    [pscustomobject]@{
        Consistency           = $_.Name
        Runs                  = $g.Count
        WriteThroughput_Med   = [Math]::Round((Get-Median $g.WriteThroughput), 2)
        WriteThroughput_Avg   = [Math]::Round((Get-Average $g.WriteThroughput), 2)
        WriteAvgMs_Med        = [Math]::Round((Get-Median $g.WriteAvgMs), 2)
        WriteAvgMs_Avg        = [Math]::Round((Get-Average $g.WriteAvgMs), 2)
        WriteP95Ms_Med        = [Math]::Round((Get-Median $g.WriteP95Ms), 2)
        WriteP95Ms_Avg        = [Math]::Round((Get-Average $g.WriteP95Ms), 2)
        WriteAvailPct_Med     = [Math]::Round((Get-Median $g.WriteAvailPct), 2)
        ReadThroughput_Med    = [Math]::Round((Get-Median $g.ReadThroughput), 2)
        ReadThroughput_Avg    = [Math]::Round((Get-Average $g.ReadThroughput), 2)
        ReadAvgMs_Med         = [Math]::Round((Get-Median $g.ReadAvgMs), 2)
        ReadAvgMs_Avg         = [Math]::Round((Get-Average $g.ReadAvgMs), 2)
        ReadP95Ms_Med         = [Math]::Round((Get-Median $g.ReadP95Ms), 2)
        ReadP95Ms_Avg         = [Math]::Round((Get-Average $g.ReadP95Ms), 2)
        ReadAvailPct_Med      = [Math]::Round((Get-Median $g.ReadAvailPct), 2)
    }
}
$summary | Export-Csv -Path $SummaryOut -NoTypeInformation -Encoding UTF8

Write-Host ""
Write-Host "=== Detail: $Output ===" -ForegroundColor Green
$all | Format-Table Consistency, Run, WriteThroughput, WriteAvgMs, WriteP95Ms, WriteAvailPct, ReadThroughput, ReadAvgMs, ReadP95Ms, ReadAvailPct -AutoSize

Write-Host ""
Write-Host "=== Summary MEDIAN: $SummaryOut ===" -ForegroundColor Green
$summary | Format-Table Consistency, Runs,
    WriteThroughput_Med, WriteAvgMs_Med, WriteP95Ms_Med, WriteAvailPct_Med,
    ReadThroughput_Med, ReadAvgMs_Med, ReadP95Ms_Med, ReadAvailPct_Med -AutoSize

Write-Host ""
Write-Host "=== Summary AVG (для сравнения) ===" -ForegroundColor Green
$summary | Format-Table Consistency, Runs,
    WriteThroughput_Avg, WriteAvgMs_Avg, WriteP95Ms_Avg,
    ReadThroughput_Avg, ReadAvgMs_Avg, ReadP95Ms_Avg -AutoSize