# Regenerates the Inno Setup wizard artwork from src\main\resources\icon.png (the app icon, drawn by tools\AppIcon.java). Each picture
# is made at three sizes, which Inno Setup picks from by the screen's scaling, so it stays sharp on high-DPI screens:
#   wizard-large*.bmp   the banner on the Welcome and Finish pages (164x314 at 100%): flat dark, the logo, the name
#   wizard-small*.bmp   the small logo in the header of the inner pages (55x55 at 100%)
# Flat colours only, like the app: no gradients, no glow.
# Run from the repo root:  powershell -File packaging\windows\make-installer-art.ps1

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$root = Resolve-Path "$PSScriptRoot\..\.."
$logo = [System.Drawing.Image]::FromFile((Join-Path $root 'src\main\resources\icon.png'))

function New-Canvas([int]$w, [int]$h) {
    $bmp = New-Object System.Drawing.Bitmap $w, $h, ([System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $g.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    return $bmp, $g
}

function New-Font([double]$px, [System.Drawing.FontStyle]$style) {
    return New-Object System.Drawing.Font('Segoe UI', [single]$px, $style, [System.Drawing.GraphicsUnit]::Pixel)
}

# ---- the banner: the dark editor colour (#1e1f22), the logo, the name, one line under it ------------------------------------
foreach ($size in @(@(164, 314, ''), @(246, 459, '-150'), @(328, 604, '-200'))) {
    $w = $size[0]; $h = $size[1]; $s = $w / 164.0
    $bmp, $g = New-Canvas $w $h
    $g.Clear([System.Drawing.Color]::FromArgb(30, 31, 34))

    $icon = 72 * $s
    $g.DrawImage($logo, [single](($w - $icon) / 2), [single](92 * $s), [single]$icon, [single]$icon)

    $fmt = New-Object System.Drawing.StringFormat
    $fmt.Alignment = [System.Drawing.StringAlignment]::Center
    $name = New-Font (19 * $s) ([System.Drawing.FontStyle]::Bold)
    $white = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(223, 225, 229))
    $g.DrawString('QueryExe', $name, $white, (New-Object System.Drawing.RectangleF 0, (180 * $s), $w, (30 * $s)), $fmt)
    $tag = New-Font (11.5 * $s) ([System.Drawing.FontStyle]::Regular)
    $muted = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(154, 158, 166))
    $g.DrawString("A desktop`r`ndatabase client", $tag, $muted, (New-Object System.Drawing.RectangleF 0, (212 * $s), $w, (40 * $s)), $fmt)

    $g.Dispose()
    $bmp.Save((Join-Path $PSScriptRoot "wizard-large$($size[2]).bmp"), [System.Drawing.Imaging.ImageFormat]::Bmp)
    $bmp.Dispose()
}

# ---- the small logo: the inner pages have a white header ---------------------------------------------------
foreach ($size in @(@(55, 55, ''), @(83, 80, '-150'), @(110, 106, '-200'))) {
    $w = $size[0]; $h = $size[1]
    $bmp, $g = New-Canvas $w $h
    $g.Clear([System.Drawing.Color]::White)
    $edge = [Math]::Min($w, $h) - 8 * ($w / 55.0)
    $g.DrawImage($logo, [single](($w - $edge) / 2), [single](($h - $edge) / 2), [single]$edge, [single]$edge)
    $g.Dispose()
    $bmp.Save((Join-Path $PSScriptRoot "wizard-small$($size[2]).bmp"), [System.Drawing.Imaging.ImageFormat]::Bmp)
    $bmp.Dispose()
}

$logo.Dispose()
"wrote the wizard pictures in $PSScriptRoot"
