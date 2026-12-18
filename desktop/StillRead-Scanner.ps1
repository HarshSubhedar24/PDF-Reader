[CmdletBinding(DefaultParameterSetName = 'Scanner')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Images')]
    [string[]] $Images,
    [Parameter(ParameterSetName = 'Scanner')]
    [switch] $List,
    [Parameter(ParameterSetName = 'Scanner')]
    [ValidateRange(1, 100)]
    [int] $PageLimit = 100,
    [string] $Output,
    [string] $Title,
    [string] $Author,
    [string] $Subject
)

$ErrorActionPreference = 'Stop'

function Get-WiaProperty($Owner, [int] $Id) {
    foreach ($property in $Owner.Properties) {
        if ($property.PropertyID -eq $Id) { return $property }
    }
}

function Select-Option([string] $Prompt, [string[]] $Options) {
    for ($i = 0; $i -lt $Options.Count; $i++) {
        Write-Host ('{0}. {1}' -f ($i + 1), $Options[$i])
    }
    $selected = 0
    $answer = Read-Host $Prompt
    if (-not [int]::TryParse($answer, [ref] $selected) -or $selected -lt 1 -or $selected -gt $Options.Count) {
        throw 'Choose the number of an available option.'
    }
    return ($selected - 1)
}

function Get-WiaSources($Device) {
    $rootSelection = Get-WiaProperty $Device 3088
    $rootCapabilities = Get-WiaProperty $Device 3086
    foreach ($item in $Device.Items) {
        $category = Get-WiaProperty $item 4125
        $x = Get-WiaProperty $item 6147
        $y = Get-WiaProperty $item 6148
        if (-not $x -and -not $y) { continue }
        $selection = Get-WiaProperty $item 3088
        $pages = Get-WiaProperty $item 3096
        $caps = Get-WiaProperty $item 3086
        $name = if ($category) { ([string] $category.Value).Trim('{}').ToUpperInvariant() } else { '' }
        switch ($name) {
            'FB607B1F-43F3-488B-855B-FB703EC342A6' {
                [pscustomobject] @{ Name = 'Flatbed'; Item = $item; X = $x; Y = $y; Feeder = $false }
            }
            'FE131934-F84C-42AD-8DA4-6129CDDD7288' {
                $duplex = $false
                if ($selection -and -not $selection.IsReadOnly -and $selection.SubType -eq 3) {
                    $duplex = ($selection.SubTypeValues | Where-Object { ([int] $_ -band 4) -ne 0 }) -ne $null
                }
                if ($caps -and ([int] $caps.Value -band 4) -ne 0 -and $selection -and -not $selection.IsReadOnly) {
                    $duplex = $true
                }
                [pscustomobject] @{
                    Name = 'Document feeder'; Item = $item; X = $x; Y = $y; Feeder = $true
                    Selection = $selection; Pages = $pages; Duplex = $duplex; Legacy = $false
                }
            }
            '' {
                if ($rootSelection -and -not $rootSelection.IsReadOnly -and $rootCapabilities) {
                    $flags = [int] $rootCapabilities.Value
                    if ($flags -band 2) {
                        [pscustomobject] @{
                            Name = 'Flatbed'; Item = $item; X = $x; Y = $y; Feeder = $false
                            Selection = $rootSelection; Legacy = $true
                        }
                    }
                    if ($flags -band 1) {
                        [pscustomobject] @{
                            Name = 'Document feeder'; Item = $item; X = $x; Y = $y; Feeder = $true
                            Selection = $rootSelection; Pages = Get-WiaProperty $Device 3096
                            Duplex = ($flags -band 4) -ne 0; Legacy = $true
                        }
                    }
                } else {
                    [pscustomobject] @{ Name = 'Scanner default'; Item = $item; X = $x; Y = $y; Feeder = $false }
                }
            }
        }
    }
}

function Test-Dpi($Property, [int] $Dpi) {
    if (-not $Property -or $Property.IsReadOnly) { return $false }
    switch ($Property.SubType) {
        1 {
            $step = [Math]::Max(1, [int] $Property.SubTypeStep)
            return $Dpi -ge $Property.SubTypeMin -and $Dpi -le $Property.SubTypeMax -and
                (($Dpi - $Property.SubTypeMin) % $step) -eq 0
        }
        2 { return @($Property.SubTypeValues) -contains $Dpi }
        default { return $false }
    }
}

function Write-Ascii([IO.Stream] $Stream, [string] $Value) {
    $bytes = [Text.Encoding]::ASCII.GetBytes($Value)
    $Stream.Write($bytes, 0, $bytes.Length)
}

function ConvertTo-PdfString([string] $Value) {
    $hex = [BitConverter]::ToString([Text.Encoding]::BigEndianUnicode.GetBytes($Value)).Replace('-', '')
    return "<FEFF$hex>"
}

function Write-ScanPdf([string[]] $Paths, [string] $Destination) {
    Add-Type -AssemblyName System.Drawing
    $temporary = "$Destination.$([guid]::NewGuid()).tmp"
    $offsets = [Collections.Generic.List[long]]::new()
    $stream = [IO.File]::Open($temporary, [IO.FileMode]::CreateNew)
    try {
        Write-Ascii $stream "%PDF-1.4`n"
        $stream.Write([byte[]] (37, 226, 227, 207, 211, 10), 0, 6)
        function Write-Object([string] $Body) {
            $offsets.Add($stream.Position)
            Write-Ascii $stream ("$($offsets.Count) 0 obj`n$Body")
        }
        Write-Object "<< /Type /Catalog /Pages 2 0 R >>`nendobj`n"
        $references = for ($i = 0; $i -lt $Paths.Count; $i++) { "$(3 + $i * 3) 0 R" }
        Write-Object "<< /Type /Pages /Count $($Paths.Count) /Kids [$($references -join ' ')] >>`nendobj`n"
        foreach ($path in $Paths) {
            $inputImage = [Drawing.Image]::FromFile($path)
            $bitmap = [Drawing.Bitmap]::new($inputImage.Width, $inputImage.Height, [Drawing.Imaging.PixelFormat]::Format24bppRgb)
            $data = [IO.MemoryStream]::new()
            try {
                $graphics = [Drawing.Graphics]::FromImage($bitmap)
                try {
                    $graphics.Clear([Drawing.Color]::White)
                    $graphics.DrawImage($inputImage, 0, 0, $bitmap.Width, $bitmap.Height)
                } finally { $graphics.Dispose() }
                $bitmap.Save($data, [Drawing.Imaging.ImageFormat]::Jpeg)
                $xdpi = $inputImage.HorizontalResolution
                $ydpi = $inputImage.VerticalResolution
                if ($xdpi -lt 40 -or $xdpi -gt 2400) { $xdpi = 150 }
                if ($ydpi -lt 40 -or $ydpi -gt 2400) { $ydpi = 150 }
                $culture = [Globalization.CultureInfo]::InvariantCulture
                $width = (72.0 * $bitmap.Width / $xdpi).ToString('0.###', $culture)
                $height = (72.0 * $bitmap.Height / $ydpi).ToString('0.###', $culture)
                $imageId = $offsets.Count + 2
                $contentId = $imageId + 1
                Write-Object "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $width $height] /Resources << /XObject << /Im0 $imageId 0 R >> >> /Contents $contentId 0 R >>`nendobj`n"
                Write-Object "<< /Type /XObject /Subtype /Image /Width $($bitmap.Width) /Height $($bitmap.Height) /BitsPerComponent 8 /ColorSpace /DeviceRGB /Filter /DCTDecode /Length $($data.Length) >>`nstream`n"
                $data.Position = 0
                $data.CopyTo($stream)
                Write-Ascii $stream "`nendstream`nendobj`n"
                $commands = "q`n$width 0 0 $height 0 0 cm`n/Im0 Do`nQ`n"
                Write-Object "<< /Length $($commands.Length) >>`nstream`n$commands"
                Write-Ascii $stream "endstream`nendobj`n"
            } finally {
                $data.Dispose()
                $bitmap.Dispose()
                $inputImage.Dispose()
            }
        }
        $metadata = "/Title $(ConvertTo-PdfString $Title) /Author $(ConvertTo-PdfString $Author) /Subject $(ConvertTo-PdfString $Subject)"
        Write-Object "<< $metadata /Creator (StillRead Scanner) >>`nendobj`n"
        $xref = $stream.Position
        Write-Ascii $stream "xref`n0 $($offsets.Count + 1)`n0000000000 65535 f `n"
        foreach ($offset in $offsets) { Write-Ascii $stream ("$($offset.ToString('0000000000')) 00000 n `n") }
        Write-Ascii $stream "trailer`n<< /Size $($offsets.Count + 1) /Root 1 0 R /Info $($offsets.Count) 0 R >>`nstartxref`n$xref`n%%EOF`n"
        $stream.Dispose()
        [IO.File]::Move($temporary, $Destination)
    } finally {
        $stream.Dispose()
        if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
    }
}

if ($PSCmdlet.ParameterSetName -eq 'Images') {
    $paths = @($Images | ForEach-Object { (Get-Item -LiteralPath $_).FullName })
} else {
    $manager = New-Object -ComObject WIA.DeviceManager
    $devices = @($manager.DeviceInfos | Where-Object { $_.Type -eq 1 })
    if ($devices.Count -eq 0) { throw 'No WIA scanner found. Install the manufacturer WIA driver or pass existing scans with -Images.' }
    if ($List) {
        foreach ($device in $devices) {
            Write-Output (Get-WiaProperty $device 7).Value
            Get-WiaSources ($device.Connect()) | Select-Object Name, Feeder, Duplex
        }
        return
    }
    $deviceNames = @($devices | ForEach-Object { (Get-WiaProperty $_ 7).Value })
    $device = $devices[(Select-Option 'Scanner' $deviceNames)].Connect()
    $sources = @(Get-WiaSources $device)
    if ($sources.Count -eq 0) { throw 'The driver did not expose a supported scan source.' }
    $source = $sources[(Select-Option 'Source' @($sources.Name))]
    $resolutions = @(75, 100, 150, 200, 300, 400, 600, 1200 | Where-Object {
        (Test-Dpi $source.X $_) -and (Test-Dpi $source.Y $_)
    })
    if ($resolutions.Count -gt 0) {
        $dpi = $resolutions[(Select-Option 'Resolution' @($resolutions | ForEach-Object { "$_ dpi" }))]
        $source.X.Value = $dpi
        $source.Y.Value = $dpi
    }
    $duplex = $false
    if ($source.Duplex) {
        $duplex = (Select-Option 'Feeder mode' @('One side', 'Both sides')) -eq 1
    }
    if ($source.Selection -and -not $source.Selection.IsReadOnly) {
        if ($source.Legacy) {
            $source.Selection.Value = if ($duplex) { 5 } elseif ($source.Feeder) { 1 } else { 2 }
        } elseif ($source.Feeder) {
            $source.Selection.Value = if ($duplex) { 4 } else { 32 }
        }
    }
    if ($source.Pages -and -not $source.Pages.IsReadOnly) { $source.Pages.Value = if ($duplex) { 2 } else { 1 } }
    $work = Join-Path ([IO.Path]::GetTempPath()) ("StillRead-WIA-" + [guid]::NewGuid())
    [IO.Directory]::CreateDirectory($work) | Out-Null
    $paths = [Collections.Generic.List[string]]::new()
}

$completed = $false
try {
    if (-not $Output) { $Output = Read-Host 'Output PDF path' }
    $destination = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
    if ([IO.Path]::GetExtension($destination) -ne '.pdf') { throw 'Choose an output filename ending in .pdf.' }
    if ([IO.File]::Exists($destination)) { throw 'That PDF already exists. Choose a new filename.' }
    if (-not $Title) { $Title = [IO.Path]::GetFileNameWithoutExtension($destination) }
    if ($PSCmdlet.ParameterSetName -eq 'Scanner') {
        $jpeg = '{B96B3CAE-0728-11D3-9D7B-0000F81EF32E}'
        for ($i = 1; $i -le $PageLimit; $i++) {
            try {
                $capture = $source.Item.Transfer($jpeg)
                if ($null -eq $capture) { break }
                $page = Join-Path $work ("page-{0:000}.jpg" -f $i)
                $capture.SaveFile($page)
                $paths.Add($page)
                Write-Host "Captured page $i"
            } catch {
                if ($source.Feeder -and $_.Exception.HResult -eq -2145320957) { break }
                throw
            }
            if (-not $source.Feeder -and (Read-Host 'Scan another flatbed page? [y/N]') -ne 'y') { break }
        }
    }
    if ($paths.Count -eq 0) { throw 'No images were captured.' }
    Write-ScanPdf $paths $destination
    $completed = $true
    Write-Output $destination
} finally {
    if ($work) {
        $resolvedWork = [IO.Path]::GetFullPath($work)
        $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\') + '\'
        if (-not $completed -and $paths.Count -gt 0) {
            Write-Warning "Captured pages are available for recovery in $resolvedWork"
        } elseif ($resolvedWork.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase)) {
            foreach ($file in [IO.Directory]::EnumerateFiles($resolvedWork, 'page-*.jpg')) { [IO.File]::Delete($file) }
            [IO.Directory]::Delete($resolvedWork)
        }
    }
}
