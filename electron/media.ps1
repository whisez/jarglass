# JarGlass media bridge: reads the Windows "now playing" session (Spotify, YouTube in a browser, any app
# that shows in the volume flyout) and controls it. Emits one JSON object per line; reads commands from stdin:
# toggle | next | prev | quit
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.IRandomAccessStreamWithContentType, Windows.Storage.Streams, ContentType = WindowsRuntime]

$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Await($op, [Type]$t) {
    $task = $asTaskGeneric.MakeGenericMethod($t).Invoke($null, @($op))
    $null = $task.Wait(4000)
    return $task.Result
}

$manager = Await ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])

$asStreamForRead = [System.IO.WindowsRuntimeStreamExtensions].GetMethod('AsStreamForRead', [Type[]]@([Windows.Storage.Streams.IInputStream]))
function Thumb($props) {
    try {
        if ($null -eq $props.Thumbnail) { return $null }
        $stream = Await ($props.Thumbnail.OpenReadAsync()) ([Windows.Storage.Streams.IRandomAccessStreamWithContentType])
        # PowerShell cannot cast the WinRT stream itself; reflection lets the CLR do the interface cast
        $net = $asStreamForRead.Invoke($null, @($stream))
        $ms = New-Object System.IO.MemoryStream
        $net.CopyTo($ms)
        $net.Dispose()
        if ($ms.Length -eq 0 -or $ms.Length -gt 4MB) { return $null }
        $bytes = $ms.ToArray()
        $mime = if ($bytes[0] -eq 0xFF) { 'image/jpeg' } else { 'image/png' }
        return "data:$mime;base64," + [Convert]::ToBase64String($bytes)
    } catch { return $null }
}

function Select-ActiveSession($mgr) {
    try {
        $sessions = $mgr.GetSessions()
        if ($sessions -and $sessions.Count -gt 0) {
            foreach ($cand in $sessions) {
                try {
                    if ($cand.GetPlaybackInfo().PlaybackStatus -eq 'Playing') { return $cand }
                } catch {}
            }
        }
    } catch {}
    return $mgr.GetCurrentSession()
}

function Clean-AppName($raw) {
    if ([string]::IsNullOrWhiteSpace($raw)) { return '' }
    $r = "$raw"
    if ($r -match '(?i)spotify') { return 'Spotify' }
    if ($r -match '(?i)chrome')  { return 'Chrome' }
    if ($r -match '(?i)msedge|edge') { return 'Edge' }
    if ($r -match '(?i)firefox') { return 'Firefox' }
    if ($r -match '(?i)brave')   { return 'Brave' }
    if ($r -match '(?i)opera')   { return 'Opera' }
    if ($r -match '(?i)vlc')     { return 'VLC' }
    if ($r -match '(?i)music')   { return 'Music' }
    return ($r -replace '\.exe$', '' -replace '^.*!', '')
}

# commands arrive on stdin without blocking the poll loop
$stdin = [System.IO.StreamReader]::new([Console]::OpenStandardInput())  # Console.In.ReadLineAsync would block
$pending = $stdin.ReadLineAsync()
$lastKey = ''
$lastThumb = $null
while ($true) {
    if ($pending.IsCompleted) {
        $cmd = $pending.Result
        if ($null -eq $cmd -or $cmd -eq 'quit') { break }
        try {
            $s = Select-ActiveSession $manager
            if ($s) {
                switch ($cmd.Trim()) {
                    'toggle' { $null = Await ($s.TryTogglePlayPauseAsync()) ([bool]) }
                    'next'   { $null = Await ($s.TrySkipNextAsync()) ([bool]) }
                    'prev'   { $null = Await ($s.TrySkipPreviousAsync()) ([bool]) }
                }
            }
        } catch {}
        $pending = $stdin.ReadLineAsync()
    }
    try {
        $s = Select-ActiveSession $manager
        if ($null -eq $s) {
            if ($lastKey -ne 'none') { '{"type":"none"}'; $lastKey = 'none' }
        } else {
            $props = Await ($s.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
            $info = $s.GetPlaybackInfo()
            $tl = $s.GetTimelineProperties()
            $key = "$($props.Title)|$($props.Artist)"
            if ($key -ne $lastKey) { $lastThumb = Thumb $props; $lastKey = $key }
            $pos = $tl.Position.TotalSeconds
            # timeline is only updated by the source now and then: extrapolate while playing
            if ($info.PlaybackStatus -eq 'Playing') { $pos += ([DateTimeOffset]::Now - $tl.LastUpdatedTime).TotalSeconds }
            [ordered]@{
                type     = 'track'
                app      = Clean-AppName $s.SourceAppUserModelId
                title    = $props.Title
                artist   = $props.Artist
                album    = $props.AlbumTitle
                status   = "$($info.PlaybackStatus)"
                position = [math]::Round([math]::Max(0, [math]::Min($pos, $tl.EndTime.TotalSeconds)), 2)
                duration = [math]::Round($tl.EndTime.TotalSeconds, 2)
                thumb    = $lastThumb
            } | ConvertTo-Json -Compress
        }
    } catch {
        '{"type":"error","msg":' + ($_.Exception.Message | ConvertTo-Json -Compress) + '}'
    }
    Start-Sleep -Milliseconds 500
}
