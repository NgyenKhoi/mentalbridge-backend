param(
    [string]$ComposeFile = 'compose.yml',
    [string]$EnvironmentFile = '.env.compose.example'
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$repositoryRoot = Split-Path -Parent $PSScriptRoot
$placeholder = 'mb650-compose-boundary-placeholder-never-a-real-secret'
$variableName = 'CARE_SUPPORT_PLAN_COMPANION_SERVICE_TOKEN'
$previousValue = [Environment]::GetEnvironmentVariable($variableName, 'Process')
$liveKitEnvironment = [ordered]@{
    'CONSULTATION_VIDEO_ENABLED' = 'true'
    'LIVEKIT_URL' = 'wss://mb384-boundary.livekit.cloud'
    'LIVEKIT_API_KEY' = 'mb384-boundary-key'
    'LIVEKIT_API_SECRET' = 'mb384-boundary-secret'
    'LIVEKIT_TOKEN_TTL' = 'PT2M'
}
$previousLiveKitEnvironment = @{}
$chatEnvironment = [ordered]@{
    'IDENTITY_COMMUNITY_CHAT_SERVICE_TOKEN' = 'synthetic-mb685-dedicated-owner-credential'
    'COMMUNITY_CHAT_ENCRYPTION_KEY' = 'synthetic-mb685-key-not-shared-with-other-services'
    'COMMUNITY_CHAT_DECRYPTION_KEYS' = '{}'
    'REALTIME_COMMUNITY_DELEGATION_PRIVATE_KEY' = 'synthetic-mb689-realtime-private-key'
    'REALTIME_COMMUNITY_DELEGATION_PUBLIC_KEY' = 'synthetic-mb689-realtime-public-key'
    'REALTIME_COMMUNITY_BFF_PUBLIC_KEY' = 'synthetic-mb689-bff-public-key'
}
$previousChatEnvironment = @{}
$failures = [System.Collections.Generic.List[string]]::new()

function Add-Failure([string]$Message) {
    $failures.Add($Message)
}

function Has-Property($Object, [string]$Name) {
    return $null -ne $Object -and $null -ne $Object.PSObject.Properties[$Name]
}

Push-Location $repositoryRoot
try {
    [Environment]::SetEnvironmentVariable($variableName, $placeholder, 'Process')
    foreach ($entry in $liveKitEnvironment.GetEnumerator()) {
        $previousLiveKitEnvironment[$entry.Key] = [Environment]::GetEnvironmentVariable($entry.Key, 'Process')
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    foreach ($entry in $chatEnvironment.GetEnumerator()) {
        $previousChatEnvironment[$entry.Key] = [Environment]::GetEnvironmentVariable($entry.Key, 'Process')
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    $jsonLines = @(& docker compose --file $ComposeFile --env-file $EnvironmentFile --profile demo --profile full-test config --format json --no-env-resolution)
    if ($LASTEXITCODE -ne 0) {
        throw 'docker compose config failed'
    }
    $configuration = ($jsonLines -join [Environment]::NewLine) | ConvertFrom-Json

    $expected = @{
        'care' = 'CARE_SUPPORT_PLAN_COMPANION_SERVICE_TOKEN'
        'journal-ai' = 'JOURNAL_AI_SUPPORT_PLAN_CARE_SERVICE_TOKEN'
    }
    foreach ($entry in $expected.GetEnumerator()) {
        if (-not (Has-Property $configuration.services $entry.Key)) {
            Add-Failure "Missing Compose service '$($entry.Key)'"
            continue
        }
        $service = $configuration.services.PSObject.Properties[$entry.Key].Value
        if (-not (Has-Property $service 'environment')) {
            Add-Failure "Service '$($entry.Key)' has no environment configuration"
            continue
        }
        $environment = $service.environment
        if (-not (Has-Property $environment $entry.Value)) {
            Add-Failure "Service '$($entry.Key)' is missing '$($entry.Value)'"
            continue
        }
        if ([string]$environment.PSObject.Properties[$entry.Value].Value -ne $placeholder) {
            Add-Failure "Service '$($entry.Key)' does not receive the shared Companion credential"
        }
    }

    $restrictedNames = @(
        'CARE_SUPPORT_PLAN_COMPANION_SERVICE_TOKEN',
        'JOURNAL_AI_SUPPORT_PLAN_CARE_SERVICE_TOKEN'
    )
    foreach ($serviceProperty in $configuration.services.PSObject.Properties) {
        $serviceName = $serviceProperty.Name
        if (-not (Has-Property $serviceProperty.Value 'environment')) {
            continue
        }
        $environment = $serviceProperty.Value.environment
        if ($null -eq $environment) {
            continue
        }
        foreach ($restrictedName in $restrictedNames) {
            if ((Has-Property $environment $restrictedName) -and
                (-not $expected.ContainsKey($serviceName) -or $expected[$serviceName] -ne $restrictedName)) {
                Add-Failure "Service '$serviceName' must not receive '$restrictedName'"
            }
        }
        foreach ($environmentProperty in $environment.PSObject.Properties) {
            if ([string]$environmentProperty.Value -eq $placeholder -and
                (-not $expected.ContainsKey($serviceName) -or $expected[$serviceName] -ne $environmentProperty.Name)) {
                Add-Failure "Service '$serviceName' receives the shared Companion credential through '$($environmentProperty.Name)'"
            }
        }
    }

    # Eureka is off in Compose, so an empty Feign base URL cannot resolve its owner.
    $careBaseUrlKeys = [regex]::Matches((Get-Content -LiteralPath 'care-service/src/main/resources/application.yml' -Raw), '\$\{([A-Z0-9_]+_BASE_URL)[:}]') |
        ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique
    foreach ($key in $careBaseUrlKeys) {
        if (-not (Has-Property $configuration.services.care.environment $key) -or [string]::IsNullOrWhiteSpace([string]$configuration.services.care.environment.PSObject.Properties[$key].Value)) {
            Add-Failure "Service 'care' is missing owner URL '$key'"
        }
    }

    if (-not (Has-Property $configuration.services 'consultation')) {
        Add-Failure "Missing Compose service 'consultation'"
    }
    else {
        $consultation = $configuration.services.consultation
        if (-not (Has-Property $consultation 'environment')) {
            Add-Failure "Service 'consultation' has no environment configuration"
        }
        else {
            foreach ($entry in $liveKitEnvironment.GetEnumerator()) {
                if (-not (Has-Property $consultation.environment $entry.Key)) {
                    Add-Failure "Service 'consultation' is missing '$($entry.Key)'"
                    continue
                }
                if ([string]$consultation.environment.PSObject.Properties[$entry.Key].Value -ne $entry.Value) {
                    Add-Failure "Service 'consultation' does not receive '$($entry.Key)' from deployment configuration"
                }
            }
        }
    }

    foreach ($serviceProperty in $configuration.services.PSObject.Properties) {
        if ($serviceProperty.Name -eq 'consultation' -or -not (Has-Property $serviceProperty.Value 'environment')) {
            continue
        }
        foreach ($entry in $liveKitEnvironment.GetEnumerator()) {
            if (Has-Property $serviceProperty.Value.environment $entry.Key) {
                Add-Failure "Service '$($serviceProperty.Name)' must not receive '$($entry.Key)'"
            }
        }
    }

    foreach ($entry in $chatEnvironment.GetEnumerator()) {
        $allowed = if ($entry.Key -eq 'IDENTITY_COMMUNITY_CHAT_SERVICE_TOKEN') { @('identity', 'community') }
            elseif ($entry.Key -in @('REALTIME_COMMUNITY_DELEGATION_PRIVATE_KEY', 'REALTIME_COMMUNITY_BFF_PUBLIC_KEY')) { @('realtime') }
            else { @('community') }
        foreach ($serviceName in $allowed) {
            $service = $configuration.services.PSObject.Properties[$serviceName].Value
            if (-not (Has-Property $service.environment $entry.Key) -or [string]$service.environment.PSObject.Properties[$entry.Key].Value -ne $entry.Value) {
                Add-Failure "Service '$serviceName' does not receive exact Community chat configuration '$($entry.Key)'"
            }
        }
        foreach ($serviceProperty in $configuration.services.PSObject.Properties) {
            if ($allowed -contains $serviceProperty.Name -or -not (Has-Property $serviceProperty.Value 'environment')) { continue }
            foreach ($property in $serviceProperty.Value.environment.PSObject.Properties) {
                if ($property.Name -eq $entry.Key -or ($entry.Key -ne 'COMMUNITY_CHAT_DECRYPTION_KEYS' -and [string]$property.Value -eq $entry.Value)) {
                    Add-Failure "Service '$($serviceProperty.Name)' must not receive Community chat secret '$($entry.Key)'"
                }
            }
        }
    }

    # Care fails closed on account status, so the controlled E2E stack needs the Identity URL and a shared token.
    $e2eLines = @(& docker compose --file 'docker-compose.local.yml' --file 'docker-compose.e2e.yml' config --format json --no-env-resolution)
    if ($LASTEXITCODE -ne 0) {
        throw 'docker compose config failed for docker-compose.e2e.yml'
    }
    $e2e = ($e2eLines -join [Environment]::NewLine) | ConvertFrom-Json
    $e2eCare = $e2e.services.care.environment
    $e2eIdentity = $e2e.services.identity.environment
    if (-not (Has-Property $e2eCare 'IDENTITY_SERVICE_BASE_URL') -or [string]::IsNullOrWhiteSpace([string]$e2eCare.IDENTITY_SERVICE_BASE_URL)) {
        Add-Failure "E2E service 'care' is missing 'IDENTITY_SERVICE_BASE_URL'"
    }
    if (-not (Has-Property $e2eCare 'CARE_IDENTITY_ACCOUNT_STATUS_SERVICE_TOKEN') -or ([string]$e2eCare.CARE_IDENTITY_ACCOUNT_STATUS_SERVICE_TOKEN).Length -lt 32 -or
        -not (Has-Property $e2eIdentity 'IDENTITY_ACCOUNT_STATUS_CARE_SERVICE_TOKEN') -or
        [string]$e2eIdentity.IDENTITY_ACCOUNT_STATUS_CARE_SERVICE_TOKEN -ne [string]$e2eCare.CARE_IDENTITY_ACCOUNT_STATUS_SERVICE_TOKEN) {
        Add-Failure "E2E services 'care' and 'identity' must share an account-status token of at least 32 characters"
    }

    if ($failures.Count -gt 0) {
        $failures | ForEach-Object { Write-Error $_ }
        throw "Compose credential boundary verification failed with $($failures.Count) error(s)"
    }
    Write-Output 'Compose credential boundaries verified for Companion, Consultation LiveKit and Community chat configuration.'
}
finally {
    [Environment]::SetEnvironmentVariable($variableName, $previousValue, 'Process')
    foreach ($entry in $previousLiveKitEnvironment.GetEnumerator()) {
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    foreach ($entry in $previousChatEnvironment.GetEnumerator()) {
        [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
    }
    Pop-Location
}
