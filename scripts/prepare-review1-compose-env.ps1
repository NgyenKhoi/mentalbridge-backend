#!/usr/bin/env pwsh

param(
    [string]$OutputPath = ".env",
    [switch]$Force
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$repositoryRoot = Split-Path -Parent $PSScriptRoot
$resolvedOutputPath = if ([IO.Path]::IsPathRooted($OutputPath)) {
    $OutputPath
} else {
    Join-Path $repositoryRoot $OutputPath
}

if ((Test-Path -LiteralPath $resolvedOutputPath) -and -not $Force) {
    throw "Refusing to overwrite $resolvedOutputPath. Pass -Force only when replacement is intentional."
}

function New-RsaSecrets([string]$Name) {
    $directory = Join-Path $repositoryRoot ".local/$Name"
    & (Join-Path $PSScriptRoot "generate-local-jwt-keys.ps1") -OutputDirectory $directory | Out-Host
    if ($LASTEXITCODE -ne 0) {
        throw "$Name secret generation failed."
    }
    $secrets = @{}
    Get-Content -LiteralPath (Join-Path $directory "identity-secrets.env") | ForEach-Object {
        $separator = $_.IndexOf('=')
        if ($separator -gt 0) {
            $secrets[$_.Substring(0, $separator)] = $_.Substring($separator + 1)
        }
    }
    $secrets
}

$identitySecrets = New-RsaSecrets "identity-secrets"
$delegationKeys = New-RsaSecrets "realtime-community-delegation"
$bffKeys = New-RsaSecrets "realtime-community-bff"

function New-UrlSafeSecret {
    $bytes = [byte[]]::new(32)
    $generator = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $generator.GetBytes($bytes)
    } finally {
        $generator.Dispose()
    }
    [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

function New-Base64Key {
    $bytes = [byte[]]::new(32)
    $generator = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $generator.GetBytes($bytes)
    } finally {
        $generator.Dispose()
    }
    [Convert]::ToBase64String($bytes)
}

$redisPassword = New-UrlSafeSecret
$values = @{
    IDENTITY_JWT_PRIVATE_KEY = $identitySecrets.IDENTITY_JWT_PRIVATE_KEY
    IDENTITY_JWT_PUBLIC_KEY = $identitySecrets.IDENTITY_JWT_PUBLIC_KEY
    IDENTITY_ENCRYPTION_KEY = $identitySecrets.IDENTITY_ENCRYPTION_KEY
    CARE_IDEMPOTENCY_HMAC_KEY = New-UrlSafeSecret
    REDIS_PASSWORD = $redisPassword
    REALTIME_REDIS_URL = "redis://:$redisPassword@redis:6379"
    CARE_REDIS_URL = "redis://:$redisPassword@redis:6379"
    REALTIME_MESSAGE_ENCRYPTION_KEY = New-Base64Key
    # Service-to-service credentials inside this stack only; keys that protect shared data stay with the secret source.
    IDENTITY_NOTIFICATION_SERVICE_TOKEN = New-UrlSafeSecret
    JOURNAL_AI_REMINDER_SERVICE_TOKEN = New-UrlSafeSecret
    CARE_SUPPORT_PLAN_COMPANION_SERVICE_TOKEN = New-UrlSafeSecret
    CONSULTATION_EVIDENCE_SERVICE_TOKEN = New-UrlSafeSecret
    IDENTITY_ACCOUNT_STATUS_CARE_SERVICE_TOKEN = New-UrlSafeSecret
    IDENTITY_ACCOUNT_STATUS_COMMUNITY_SERVICE_TOKEN = New-UrlSafeSecret
    IDENTITY_ACCOUNT_STATUS_CONSULTATION_SERVICE_TOKEN = New-UrlSafeSecret
    REALTIME_COMMUNITY_DELEGATION_PRIVATE_KEY = $delegationKeys.IDENTITY_JWT_PRIVATE_KEY
    REALTIME_COMMUNITY_DELEGATION_PUBLIC_KEY = $delegationKeys.IDENTITY_JWT_PUBLIC_KEY
    REALTIME_COMMUNITY_DELEGATION_KEY_ID = "review1-community-delegation-v1"
    REALTIME_COMMUNITY_BFF_PRIVATE_KEY = $bffKeys.IDENTITY_JWT_PRIVATE_KEY
    REALTIME_COMMUNITY_BFF_PUBLIC_KEY = $bffKeys.IDENTITY_JWT_PUBLIC_KEY
    REALTIME_COMMUNITY_BFF_KEY_ID = "review1-community-bff-v1"
}

$templatePath = Join-Path $repositoryRoot ".env.compose.example"
$rendered = Get-Content -LiteralPath $templatePath | ForEach-Object {
    $separator = $_.IndexOf('=')
    if ($separator -le 0) {
        return $_
    }
    $key = $_.Substring(0, $separator)
    if ($values.ContainsKey($key)) {
        return "$key=$($values[$key])"
    }
    $_
}

$renderedValues = @{}
foreach ($line in $rendered) {
    $separator = $line.IndexOf('=')
    if ($separator -gt 0 -and -not $line.StartsWith('#')) {
        $renderedValues[$line.Substring(0, $separator)] = $line.Substring($separator + 1)
    }
}
$composeText = Get-Content -LiteralPath (Join-Path $repositoryRoot "compose.yml") -Raw
$blankRequired = @([regex]::Matches($composeText, '\$\{([A-Z0-9_]+):\?') | ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique |
    Where-Object { -not $renderedValues.ContainsKey($_) -or [string]::IsNullOrWhiteSpace($renderedValues[$_]) })
if ($blankRequired.Count -gt 0) {
    throw "compose.yml requires keys that .env.compose.example leaves blank and this script does not generate: $($blankRequired -join ', ')"
}

[IO.File]::WriteAllLines($resolvedOutputPath, $rendered, [Text.UTF8Encoding]::new($false))
$placeholders = @($renderedValues.Keys | Where-Object { $renderedValues[$_] -match 'replace-|\.example\b' } | Sort-Object)
Write-Output "Created ignored Review 1 Compose environment file at $resolvedOutputPath."
Write-Output "Before starting Compose, set these keys from the deployment secret source: $($placeholders -join ', ')"
