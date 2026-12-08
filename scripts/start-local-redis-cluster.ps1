param(
    [ValidateRange(1024, 55533)]
    [int] $FirstPort = 7001,
    [string] $DataDirectory = (Join-Path $env:LOCALAPPDATA 'LocalHub/redis-cluster'),
    [ValidateSet(0, 1)]
    [int] $Replicas = 0,
    [switch] $AllowReplicaFailover
)

$ErrorActionPreference = 'Stop'

function Get-TcpListeners([int[]] $LocalPorts) {
    $rows = & netstat.exe -ano
    if ($LASTEXITCODE -ne 0) { throw '无法检查本机 TCP 监听端口。' }
    foreach ($row in $rows) {
        if ($row -match '^\s*TCP\s+(\S+):(\d+)\s+\S+\s+LISTENING\s+(\d+)\s*$' -and
            [int] $Matches[2] -in $LocalPorts) {
            [pscustomobject] @{
                LocalAddress = $Matches[1]
                LocalPort = [int] $Matches[2]
                OwningProcess = [int] $Matches[3]
            }
        }
    }
}

$lastPort = $FirstPort + 3 * (1 + $Replicas) - 1
if ($lastPort + 10000 -gt 65535) {
    throw '三主三从时 FirstPort 不能大于 55530。'
}
$client = (Get-Command redis-cli.exe).Source
$ports = @($FirstPort..$lastPort)
$busPorts = $ports | ForEach-Object { $_ + 10000 }
$noFailover = if ($AllowReplicaFailover) { 'no' } else { 'yes' }
$addresses = $ports | ForEach-Object { "127.0.0.1:$_" }
$dataPath = [IO.Path]::GetFullPath($DataDirectory)
$processes = @{}

$existingNodes = @($ports | Where-Object {
    Test-Path -LiteralPath (Join-Path $dataPath "node-$_/nodes.conf")
})
if ($existingNodes.Count -ne 0 -and $existingNodes.Count -ne $ports.Count) {
    throw '集群节点配置不完整，请检查数据目录并按 README 恢复。'
}

$listeners = @(Get-TcpListeners ($ports + $busPorts))
if ($listeners.Count -gt 0) {
    foreach ($port in $ports) {
        $listener = $listeners | Where-Object { $_.LocalAddress -eq '127.0.0.1' -and $_.LocalPort -eq $port }
        $busListener = $listeners | Where-Object { $_.LocalAddress -eq '127.0.0.1' -and $_.LocalPort -eq ($port + 10000) }
        if (!$listener -or $busListener.OwningProcess -ne $listener.OwningProcess -or
            (Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue).ProcessName -ne 'redis-server') {
            throw "Redis 集群端口已占用，节点 ${port} 的客户端端口或总线端口与预期不符。"
        }

        $info = & $client -p $port CLUSTER INFO
        if ($info -notcontains 'cluster_state:ok' -or $info -notcontains 'cluster_slots_ok:16384' -or
            $info -notcontains "cluster_known_nodes:$($ports.Count)") {
            throw "Redis ${port} 的集群未就绪或节点数量与启动配置不符。"
        }

        $settings = & $client -p $port -3 --json CONFIG GET cluster-config-file cluster-replica-no-failover |
            ConvertFrom-Json
        $nodeConfig = Join-Path $dataPath "node-$port/nodes.conf"
        if (!$settings.'cluster-config-file' -or
            [IO.Path]::GetFullPath($settings.'cluster-config-file') -ne [IO.Path]::GetFullPath($nodeConfig) -or
            $settings.'cluster-replica-no-failover' -ne $noFailover) {
            throw "Redis ${port} 正在运行，但节点配置路径或副本提升策略与启动配置不符。"
        }
    }
    Write-Output "Redis Cluster already running: $($addresses -join ',')"
    return
}

$server = (Get-Command redis-server.exe).Source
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
            $listener = Get-TcpListeners $port | Where-Object LocalAddress -eq '127.0.0.1'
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
        $listener = Get-TcpListeners $port | Where-Object LocalAddress -eq '127.0.0.1'
        if ($listener.OwningProcess -eq $processes[$port].Id) { & $client -p $port SHUTDOWN }
    }
    throw
}
