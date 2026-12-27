$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$network = [Windows.Networking.Connectivity.NetworkInformation, Windows.Networking.Connectivity, ContentType=WindowsRuntime]

function Get-WiredLan {
    $adapters = @(Get-NetAdapter -Physical | Where-Object {
        $_.Status -eq 'Up' -and $_.InterfaceType -eq 6 -and $_.HardwareInterface -eq $true -and $_.Virtual -eq $false
    })
    if (!$adapters.Count) { return }
    $connections = @(Get-NetConnectionProfile)
    $profiles = $network::GetConnectionProfiles()
    foreach ($adapter in $adapters) {
        try { Get-AdapterRows $adapter $connections $profiles } catch { continue }
    }
}

function Get-AdapterRows($adapter, $connections, $profiles) {
    $id = [Guid]$adapter.InterfaceGuid
    $connectionsHere = @($connections | Where-Object InterfaceIndex -eq $adapter.ifIndex)
    if ($connectionsHere.Count -ne 1 -or $connectionsHere[0].NetworkCategory -ne 'Private') { return }
    # InstanceID on the connection profile can identify the adapter, not the network.
    $matchesHere = @($profiles | Where-Object { $_.NetworkAdapter.NetworkAdapterId -eq $id })
    if ($matchesHere.Count -ne 1) { return }
    $networkId = [Guid]$matchesHere[0].NetworkAdapter.NetworkItem.NetworkId
    if ($id -eq [Guid]::Empty -or $networkId -eq [Guid]::Empty -or $networkId -eq $id) { return }
    foreach ($ip in Get-NetIPAddress -InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 -AddressState Preferred) {
        if ($ip.SkipAsSource) { continue }
        [pscustomobject]@{
            adapterId = $id.ToString('D'); networkId = $networkId.ToString('D')
            name = $adapter.Name; address = $ip.IPAddress; prefix = [int]$ip.PrefixLength
        }
    }
}

# One request per snapshot. A closed parent pipe also stops this helper.
while ($null -ne [Console]::ReadLine()) {
    try { $result = ConvertTo-Json -InputObject @(Get-WiredLan) -Compress }
    catch { $result = '[]' }
    [Console]::WriteLine($result)
}
