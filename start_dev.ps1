<#
.SYNOPSIS
    UTFP 城市交通流量监测与短时预测系统 —— 一键本地开发环境启动脚本 (Windows PowerShell 5.1+)

.DESCRIPTION
    自动加载根目录 .env 环境变量，检查 Python / JDK / Maven / Node.js 依赖环境，
    并在三个独立终端窗口中依次启动：
      1. Python FastAPI 预测微服务  (http://127.0.0.1:8001)
      2. Spring Boot 业务后端       (http://127.0.0.1:8080)
      3. Vue 3 + Vite 前端          (http://localhost:5173)

.EXAMPLE
    .\start_dev.ps1
    .\start_dev.ps1 -DryRun
    .\start_dev.ps1 -SkipPortCheck
#>

[CmdletBinding()]
param(
    [switch]$SkipPortCheck,
    [switch]$SkipEnv,
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

try {
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
} catch {
    # Ignore console encoding errors in non-interactive hosts
}

$ProjectRoot   = $PSScriptRoot
$EnvFile       = Join-Path $ProjectRoot '.env'
$PredictDir    = Join-Path $ProjectRoot 'predict-service'
$PredictPython = Join-Path $PredictDir '.venv\Scripts\python.exe'
$BackendDir    = Join-Path $ProjectRoot 'backend'
$FrontendDir   = Join-Path $ProjectRoot 'frontend'
$NodeModules   = Join-Path $FrontendDir 'node_modules'

function Write-Step {
    param([string]$Message)
    Write-Host "[UTFP] $Message" -ForegroundColor Cyan
}

function Write-Ok {
    param([string]$Message)
    Write-Host "  [OK] $Message" -ForegroundColor Green
}

function Write-Warn {
    param([string]$Message)
    Write-Host "  [WARN] $Message" -ForegroundColor Yellow
}

function Write-Fail {
    param([string]$Message)
    Write-Host "  [ERROR] $Message" -ForegroundColor Red
}

function Load-DotEnv {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) {
        Write-Warn "未找到 .env 文件 ($Path)，将使用默认配置或系统环境变量。可复制 .env.example 为 .env 后配置。"
        return
    }
    $count = 0
    $lines = Get-Content -LiteralPath $Path -Encoding UTF8
    foreach ($rawLine in $lines) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith('#')) {
            continue
        }
        $eqIdx = $line.IndexOf('=')
        if ($eqIdx -lt 1) {
            continue
        }
        $key = $line.Substring(0, $eqIdx).Trim()
        $val = $line.Substring($eqIdx + 1).Trim()
        # Strip optional matching single/double quotes
        if (($val.Length -ge 2) -and (
            ($val.StartsWith('"') -and $val.EndsWith('"')) -or
            ($val.StartsWith("'") -and $val.EndsWith("'"))
        )) {
            $val = $val.Substring(1, $val.Length - 2)
        }
        [System.Environment]::SetEnvironmentVariable($key, $val, 'Process')
        $count++
    }
    Write-Ok "已从 .env 加载 $count 个环境变量"
}

function Test-CommandExists {
    param([string]$Name)
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    return ($null -ne $cmd)
}

function Test-PortInUse {
    param([int]$Port)
    try {
        $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
        if ($null -ne $conn) {
            return $true
        }
    } catch {
        # Fallback to netstat check
        $netstat = netstat -ano 2>$null | Select-String -Pattern ":$Port\s+.*LISTENING"
        if ($null -ne $netstat) {
            return $true
        }
    }
    return $false
}

Write-Host ''
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host '  UTFP 城市交通流量监测与短时预测系统 - 本地开发环境启动器' -ForegroundColor White
Write-Host '============================================================' -ForegroundColor DarkCyan
Write-Host ''

# 1. Load .env into current process environment (inherited by child windows)
if (-not $SkipEnv) {
    Write-Step '步骤 1/3: 加载环境变量 (.env)'
    Load-DotEnv -Path $EnvFile
} else {
    Write-Step '步骤 1/3: 已跳过 .env 加载 (-SkipEnv)'
}

# 2. Check prerequisites
Write-Step '步骤 2/3: 检查运行环境与依赖'
$hasError = $false

if (Test-Path -LiteralPath $PredictPython) {
    Write-Ok "Python 虚拟环境: $PredictPython"
} else {
    Write-Fail "未找到 Python 虚拟环境: $PredictPython"
    Write-Host '         请先在 predict-service 目录创建 .venv 并安装 requirements.txt' -ForegroundColor Gray
    $hasError = $true
}

if (-not (Test-Path -LiteralPath (Join-Path $PredictDir 'main.py'))) {
    Write-Fail "未找到预测服务入口: $(Join-Path $PredictDir 'main.py')"
    $hasError = $true
}

if (Test-CommandExists 'java') {
    Write-Ok 'Java (JDK) 已就绪'
} else {
    Write-Fail '未在 PATH 中找到 java 命令，请安装 JDK 21+ 并配置 JAVA_HOME/PATH'
    $hasError = $true
}

if (Test-CommandExists 'mvn') {
    Write-Ok 'Maven (mvn) 已就绪'
} else {
    Write-Fail '未在 PATH 中找到 mvn 命令，请安装 Maven 3.8+ 并加入 PATH'
    $hasError = $true
}

if (Test-CommandExists 'node') {
    Write-Ok 'Node.js 已就绪'
} else {
    Write-Fail '未在 PATH 中找到 node 命令，请安装 Node.js 18+ 并加入 PATH'
    $hasError = $true
}

if (Test-CommandExists 'npm') {
    Write-Ok 'npm 已就绪'
} else {
    Write-Fail '未在 PATH 中找到 npm 命令'
    $hasError = $true
}

if (Test-Path -LiteralPath $NodeModules) {
    Write-Ok "前端依赖目录已存在: $NodeModules"
} else {
    Write-Warn "未找到前端 node_modules，请先在 frontend 目录执行: npm install"
    $hasError = $true
}

if (-not $SkipPortCheck) {
    $ports = @(
        @{ Port = 8001; Name = 'Python Predict Service' },
        @{ Port = 8080; Name = 'Spring Boot Backend' },
        @{ Port = 5173; Name = 'Vue Vite Frontend' }
    )
    foreach ($item in $ports) {
        if (Test-PortInUse -Port $item.Port) {
            Write-Warn "端口 $($item.Port) ($($item.Name)) 已被占用，启动可能冲突"
        }
    }
}

if ($hasError) {
    Write-Host ''
    Write-Fail '环境检查未通过，已中止启动。请修复上述问题后重试。'
    exit 1
}

# 3. Launch all 3 services in separate PowerShell terminal windows
Write-Step '步骤 3/3: 启动三个微服务终端窗口'

$predictCmd  = "[Console]::Title = 'UTFP Predict Service (:8001)'; [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Write-Host '=== UTFP Python 预测微服务 (:8001) ===' -ForegroundColor Cyan; & '.\.venv\Scripts\python.exe' main.py"
$backendCmd  = "[Console]::Title = 'UTFP Spring Boot Backend (:8080)'; [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Write-Host '=== UTFP Spring Boot 业务后端 (:8080) ===' -ForegroundColor Green; mvn spring-boot:run"
$frontendCmd = "[Console]::Title = 'UTFP Vue Vite Frontend (:5173)'; [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Write-Host '=== UTFP Vue 3 前端开发服务器 (:5173) ===' -ForegroundColor Yellow; npm run dev"

if ($DryRun) {
    Write-Warn 'DryRun 模式：未实际打开新窗口。即将执行的启动命令如下：'
    Write-Host "  1) [predict-service] $predictCmd" -ForegroundColor Gray
    Write-Host "  2) [backend]         $backendCmd" -ForegroundColor Gray
    Write-Host "  3) [frontend]        $frontendCmd" -ForegroundColor Gray
    exit 0
}

Start-Process -FilePath 'powershell.exe' -WorkingDirectory $PredictDir  -ArgumentList @('-NoExit', '-ExecutionPolicy', 'Bypass', '-Command', $predictCmd)  | Out-Null
Write-Ok '已启动 Python FastAPI 预测微服务窗口 (:8001)'

Start-Sleep -Milliseconds 800

Start-Process -FilePath 'powershell.exe' -WorkingDirectory $BackendDir  -ArgumentList @('-NoExit', '-ExecutionPolicy', 'Bypass', '-Command', $backendCmd)  | Out-Null
Write-Ok '已启动 Spring Boot 业务后端窗口 (:8080)'

Start-Sleep -Milliseconds 800

Start-Process -FilePath 'powershell.exe' -WorkingDirectory $FrontendDir -ArgumentList @('-NoExit', '-ExecutionPolicy', 'Bypass', '-Command', $frontendCmd) | Out-Null
Write-Ok '已启动 Vue 3 + Vite 前端窗口 (:5173)'

Write-Host ''
Write-Host '============================================================' -ForegroundColor DarkGreen
Write-Host '  所有服务启动命令已派发，请在对应新窗口中查看实时日志' -ForegroundColor Green
Write-Host '------------------------------------------------------------' -ForegroundColor DarkGreen
Write-Host '  前端访问地址  : http://localhost:5173' -ForegroundColor White
Write-Host '  后端 API 地址 : http://127.0.0.1:8080' -ForegroundColor White
Write-Host '  预测健康检查  : http://127.0.0.1:8001/health' -ForegroundColor White
Write-Host '------------------------------------------------------------' -ForegroundColor DarkGreen
Write-Host '  默认登录账号  : admin / admin123       (系统管理员)' -ForegroundColor White
Write-Host '                  dispatcher / 123456    (交通调度员)' -ForegroundColor White
Write-Host '------------------------------------------------------------' -ForegroundColor DarkGreen
Write-Host '  提示：' -ForegroundColor Yellow
Write-Host '    - 首次运行请先执行 sql/init_schema.sql 与 sql/seed_data.sql' -ForegroundColor Gray
Write-Host '    - DeepSeek Key 可选；未配置时自动启用本地规则引擎降级' -ForegroundColor Gray
Write-Host '    - 停止服务：直接关闭对应窗口或在窗口内按 Ctrl+C' -ForegroundColor Gray
Write-Host '============================================================' -ForegroundColor DarkGreen
Write-Host ''
