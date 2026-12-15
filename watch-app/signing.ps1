# 两个项目可分别克隆。签名只读取已配置的备份，不生成或修改密钥。
function Resolve-WatchSigning {
    param(
        [string]$ApplicationId, [string]$Profile, [string]$Keytool,
        [string]$StoreEnv, [string]$KeyEnv, [string]$PinnedCertificate,
        [string]$RequestedKey, [string]$RequestedAlias
    )
    $manifest = [xml](Get-Content -LiteralPath (Join-Path $PSScriptRoot 'AndroidManifest.xml') -Raw)
    if ($manifest.manifest.package -cne $ApplicationId) { throw '应用包名与签名配置不符。' }
    $root = $env:WATCH_SIGNING_ROOT
    if (!$root -and $env:LOCALAPPDATA) {
        $config = Join-Path $env:LOCALAPPDATA 'Sonic/watch/signing.local.json'
        if (Test-Path -LiteralPath $config -PathType Leaf) {
            $root = (Get-Content -Raw -LiteralPath $config | ConvertFrom-Json).backupRoot
        }
    }
    if (!$root -or ![IO.Path]::IsPathFullyQualified($root)) { throw '请配置 WATCH_SIGNING_ROOT 或本机 backupRoot。' }
    $directory = Join-Path $root $ApplicationId
    if ($Profile) { $directory = Join-Path $directory "profiles/$Profile" }
    $record = Join-Path $directory 'signing.json'
    if (!(Test-Path -LiteralPath $record -PathType Leaf)) { throw '缺少该应用及渠道的原签名备份，已停止签名。' }
    $entry = Get-Content -LiteralPath $record -Raw | ConvertFrom-Json
    if ($entry.applicationId -cne $ApplicationId -or ($Profile -and $entry.profile -cne $Profile) -or
        !$entry.alias -or ($RequestedAlias -and $entry.alias -cne $RequestedAlias) -or
        !$entry.keystore -or [IO.Path]::IsPathRooted($entry.keystore) -or
        $entry.certificateSha256 -notmatch '^[0-9a-f]{64}$' -or $entry.keystoreSha256 -notmatch '^[0-9a-f]{64}$') {
        throw '签名备份清单、渠道或别名不符。'
    }
    if ($PinnedCertificate -and $entry.certificateSha256 -ne $PinnedCertificate) {
        throw '备份证书与已发布版本不符。'
    }
    $backup = [IO.Path]::GetFullPath((Join-Path $directory $entry.keystore))
    $relative = [IO.Path]::GetRelativePath($directory, $backup)
    if ($relative -match '^\.\.([\\/]|$)' -or [IO.Path]::IsPathRooted($relative) -or
        !(Test-Path -LiteralPath $backup -PathType Leaf) -or
        (Get-FileHash -LiteralPath $backup -Algorithm SHA256).Hash -ne $entry.keystoreSha256) {
        throw '签名备份文件缺失、路径越界或摘要不符。'
    }
    if ($RequestedKey -and (Get-FileHash -LiteralPath $RequestedKey -Algorithm SHA256).Hash -ne $entry.keystoreSha256) {
        throw '指定密钥与备份不一致，已保留双方。'
    }
    foreach ($name in @($StoreEnv, $KeyEnv)) {
        if (!$name -or ![Environment]::GetEnvironmentVariable($name)) { throw "请从私有凭据提供进程变量 $name" }
    }
    # keytool 只导出公钥证书，按原始 DER 数据计算摘要，避免解析本地化输出。
    $pem = & $Keytool -exportcert -rfc -keystore $backup -alias $entry.alias -storepass:env $StoreEnv
    if ($LASTEXITCODE -ne 0) { throw '无法按指定别名读取签名证书。' }
    $der = [Convert]::FromBase64String((($pem -join '') -replace '-----[A-Z ]+-----',''))
    $fingerprint = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($der))
    if ($fingerprint -ne $entry.certificateSha256) { throw '实际密钥证书与清单不符。' }
    [pscustomobject]@{ Key=$backup; Alias=$entry.alias; Certificate=$fingerprint }
}

function Confirm-WatchSignature {
    param([string]$Java, [string]$Signer, [string]$Apk, [string]$Certificate)
    $report = & $Java -jar $Signer verify --verbose --print-certs $Apk
    if ($LASTEXITCODE -ne 0) { throw 'APK 签名验证失败。' }
    $certs = @($report | Select-String '^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$')
    if ($certs.Count -ne 1 -or $certs[0].Matches[0].Groups[1].Value -ne $Certificate) {
        throw '签名包证书与备份不一致，禁止交付。'
    }
}
