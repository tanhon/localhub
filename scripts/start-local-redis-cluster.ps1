param(
    [ValidateRange(1024, 55533)]
    [int] $FirstPort = 7001,
    [string] $DataDirectory = (Join-Path $env:LOCALAPPDATA 'LocalHub/redis-cluster'),
    [ValidateSet(0, 1)]
    [int] $Replicas = 0,
    [switch] $AllowReplicaFailover
)

$ErrorActionPreference = 'Stop'
$lastPort = $FirstPort + 3 * (1 + $Replicas) - 1
if ($lastPort + 10000 -gt 65535) {
    throw '三主三从时 FirstPort 不能大于 55530。'
}
$server = (Get-Command redis-server.exe).Source
$client = (Get-Command redis-cli.exe).Source
$ports = @($FirstPort..$lastPort)
$busPorts = $ports | ForEach-Object { $_ + 10000 }
$noFailover = if ($AllowReplicaFailover) { 'no' } else { 'yes' }
$addresses = $ports | ForEach-Object { "127.0.0.1:$_" }
$dataPath = [IO.Path]::GetFullPath($DataDirectory)
$processes = @{}

if (Get-NetTCPConnection -State Listen -LocalPort ($ports + $busPorts) -ErrorAction SilentlyContinue) {
    throw 'Redis 客户端端口或集群总线端口已被占用。'
}

$existingNodes = @($ports | Where-Object {
    Test-Path -LiteralPath (Join-Path $dataPath "node-$_/nodes.conf")
})
if ($existingNodes.Count -ne 0 -and $existingNodes.Count -ne $ports.Count) {
    throw '集群节点配置不完整，请检查数据目录并按 README 恢复。'
}

try {
    foreach ($port in $ports) {
        $nodePath = Join-Path $dataPath "node-$port"
        [void](New-Item -ItemType Directory -Path $nodePath -Force)
        $nodeConfig = Join-Path $nodePath 'nodes.conf'
        $logFile = Join-Path $nodePath 'redis.log'
        $arguments = @(
            '--bind', '127.0.0.1', '--port', "$port",
            '--dir', ('"{0}"' -f $nodePath), '--logfile', ('"{0}"' -f $logFile),
            '--cluster-enabled', 'yes', '--cluster-config-file', ('"{0}"' -f $nodeConfig),
            '--cluster-announce-ip', '127.0.0.1', '--cluster-node-timeout', '3000',
            '--cluster-require-full-coverage', 'yes', '--cluster-allow-reads-when-down', 'no',
            '--cluster-replica-no-failover', $noFailover,
            '--appendonly', 'yes', '--appendfsync', 'always', '--maxmemory-policy', 'noeviction'
        )
        $processes[$port] = Start-Process -FilePath $server -ArgumentList $arguments -WindowStyle Hidden -PassThru
    }

    foreach ($port in $ports) {
        $deadline = [DateTime]::UtcNow.AddSeconds(10)
        do {
            if ($processes[$port].HasExited) { throw "Redis $port 启动失败，请查看节点日志。" }
            $listener = Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort $port -State Listen -ErrorAction SilentlyContinue
            if ($listener.OwningProcess -eq $processes[$port].Id) { break }
            if ([DateTime]::UtcNow -ge $deadline) { throw "Redis $port 未监听。" }
            Start-Sleep -Milliseconds 200
        } while ($true)
    }

    if ($existingNodes.Count -eq 0) {
        & $client --cluster create @addresses --cluster-replicas $Replicas --cluster-yes
        if ($LASTEXITCODE -ne 0) { throw 'Redis Cluster 建立失败。' }
    }

    $deadline = [DateTime]::UtcNow.AddSeconds(15)
    foreach ($port in $ports) {
        while ((& $client -p $port CLUSTER INFO) -notcontains 'cluster_state:ok') {
            if ([DateTime]::UtcNow -ge $deadline) { throw "Redis $port 的集群状态未就绪。" }
            Start-Sleep -Milliseconds 200
        }
    }
    Write-Output "Redis Cluster seeds: $($addresses -join ',')"
} catch {
    foreach ($port in $processes.Keys) {
        $listener = Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort $port -State Listen -ErrorAction SilentlyContinue
        if ($listener.OwningProcess -eq $processes[$port].Id) { & $client -p $port SHUTDOWN }
    }
    throw
}
