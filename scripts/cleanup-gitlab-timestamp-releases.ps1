[CmdletBinding()]
param(
    [string]$GitLabUrl = "http://100.100.100.1:3008",
    [string]$ProjectPath = "funnetwork/LeavesAntiIllegal",
    [string]$Token = $env:GITLAB_TOKEN,
    [switch]$Execute
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($Token)) {
    throw "Set GITLAB_TOKEN or pass -Token. The token needs the api scope."
}

$apiBase = $GitLabUrl.TrimEnd("/") + "/api/v4"
$encodedProject = [uri]::EscapeDataString($ProjectPath)
$headers = @{ "PRIVATE-TOKEN" = $Token }
$timestampPattern = '^v[0-9]+\.[0-9]+\.[0-9]+-[0-9]{14}$'

function Get-AllPages {
    param([string]$Uri)

    $items = @()
    $page = 1
    while ($true) {
        $separator = if ($Uri.Contains("?")) { "&" } else { "?" }
        $response = Invoke-RestMethod -Uri "$Uri${separator}per_page=100&page=$page" -Headers $headers -Method Get
        if ($null -eq $response) {
            break
        }
        $items += $response
        if (@($response).Count -lt 100) {
            break
        }
        $page++
    }
    return $items
}

Write-Host "Reading releases from $ProjectPath ..."
$releases = Get-AllPages -Uri "$apiBase/projects/$encodedProject/releases"
$timestampReleases = @($releases | Where-Object { $_.tag_name -match $timestampPattern })

Write-Host "Reading tags from $ProjectPath ..."
$tags = Get-AllPages -Uri "$apiBase/projects/$encodedProject/repository/tags"
$timestampTags = @($tags | Where-Object { $_.name -match $timestampPattern })

$releaseTagNames = @($timestampReleases | ForEach-Object { $_.tag_name })
$orphanTags = @($timestampTags | Where-Object { $releaseTagNames -notcontains $_.name })

Write-Host ("Matched {0} timestamp releases and {1} timestamp tags ({2} orphan tags)." -f $timestampReleases.Count, $timestampTags.Count, $orphanTags.Count)
$timestampReleases | Select-Object -First 10 | ForEach-Object {
    Write-Host ("  release: {0}" -f $_.tag_name)
}
$orphanTags | Select-Object -First 10 | ForEach-Object {
    Write-Host ("  orphan tag: {0}" -f $_.name)
}

if (-not $Execute) {
    Write-Host "Dry run only. Re-run with -Execute to delete these releases and tags."
    return
}

$failedReleaseTags = @{}
$failures = 0

foreach ($release in $timestampReleases) {
    $encodedTag = [uri]::EscapeDataString($release.tag_name)
    try {
        Invoke-RestMethod -Uri "$apiBase/projects/$encodedProject/releases/$encodedTag" -Headers $headers -Method Delete | Out-Null
        Write-Host ("Deleted release: {0}" -f $release.tag_name)
    } catch {
        $failures++
        $failedReleaseTags[$release.tag_name] = $true
        Write-Host ("Failed to delete release {0}: {1}" -f $release.tag_name, $_.Exception.Message) -ForegroundColor Red
    }
}

foreach ($tag in $timestampTags) {
    if ($failedReleaseTags.ContainsKey($tag.name)) {
        Write-Host ("Skipping tag {0} because its release deletion failed." -f $tag.name) -ForegroundColor Yellow
        continue
    }
    $encodedTag = [uri]::EscapeDataString($tag.name)
    try {
        Invoke-RestMethod -Uri "$apiBase/projects/$encodedProject/repository/tags/$encodedTag" -Headers $headers -Method Delete | Out-Null
        Write-Host ("Deleted tag: {0}" -f $tag.name)
    } catch {
        $failures++
        Write-Host ("Failed to delete tag {0}: {1}" -f $tag.name, $_.Exception.Message) -ForegroundColor Red
    }
}

Write-Host ("Cleanup finished with {0} failures." -f $failures)
if ($failures -gt 0) {
    exit 1
}
