param(
    [Parameter(Mandatory)]
    [long[]] $ActivityIds,
    [uri] $BaseUrl = 'http://127.0.0.1:8080',
    [ValidateRange(0, 10000)]
    [int] $IntervalMs = 100
)

$ErrorActionPreference = 'Stop'
if ($BaseUrl.Scheme -notin @('http', 'https') -or @($ActivityIds | Where-Object { $_ -le 0 }).Count -gt 0) {
    throw '请提供 HTTP 服务地址和大于 0 的活动 ID。'
}

$ids = @($ActivityIds | Select-Object -Unique)
$failures = @()
for ($index = 0; $index -lt $ids.Count; $index++) {
    $id = $ids[$index]
    $uri = $BaseUrl.AbsoluteUri.TrimEnd('/') + "/api/activities/$id"
    try {
        $response = Invoke-RestMethod -Uri $uri -Method Get -TimeoutSec 10
        if ($response.code -ne 200 -or $response.data.id -ne $id) {
            throw '接口未返回指定活动的详情。'
        }
        Write-Output "已请求活动 $id 的详情，公开场次 $(@($response.data.sessions).Count) 个。"
    } catch {
        $failures += $id
        Write-Warning "活动 $id 的详情请求失败：$($_.Exception.Message)"
    }
    if ($IntervalMs -gt 0 -and $index -lt $ids.Count - 1) {
        Start-Sleep -Milliseconds $IntervalMs
    }
}

if ($failures.Count -gt 0) {
    throw "以下活动未完成详情读取：$($failures -join ', ')"
}
