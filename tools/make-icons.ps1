# Generate VCC icons for the web app and Android (legacy PNGs for API < 26).
# Run: powershell -ExecutionPolicy Bypass -File tools\make-icons.ps1
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$web = Join-Path $root "web"
$res = Join-Path $root "android\res"

function New-VccIcon {
    param(
        [int]$Size,
        [string]$Path,
        [double]$GlyphScale = 1.0,
        [switch]$Round
    )

    $bmp = [System.Drawing.Bitmap]::new($Size, $Size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic

    $bg = [System.Drawing.Color]::FromArgb(255, 9, 14, 20)
    if ($Round) {
        $g.Clear([System.Drawing.Color]::Transparent)
        $bgBrush = [System.Drawing.SolidBrush]::new($bg)
        $g.FillEllipse($bgBrush, 0, 0, $Size - 1, $Size - 1)
        $bgBrush.Dispose()
    } else {
        $g.Clear($bg)
    }

    $cx = $Size / 2.0
    $cy = $Size / 2.0
    $s = ($Size / 512.0) * $GlyphScale
    $r = 148 * $s

    # Soft green glow
    $glowRect = [System.Drawing.RectangleF]::new($cx - 210 * $s, $cy - 210 * $s, 420 * $s, 420 * $s)
    $glowPath = [System.Drawing.Drawing2D.GraphicsPath]::new()
    $glowPath.AddEllipse($glowRect)
    $glowBrush = [System.Drawing.Drawing2D.PathGradientBrush]::new($glowPath)
    $glowBrush.CenterColor = [System.Drawing.Color]::FromArgb(75, 53, 224, 161)
    $glowBrush.SurroundColors = @([System.Drawing.Color]::FromArgb(0, 53, 224, 161))
    $g.FillEllipse($glowBrush, $glowRect)
    $glowBrush.Dispose()
    $glowPath.Dispose()

    $green = [System.Drawing.Color]::FromArgb(255, 53, 224, 161)

    # Wide translucent halo
    $halo = [System.Drawing.Pen]::new([System.Drawing.Color]::FromArgb(38, 53, 224, 161), [float](64 * $s))
    $halo.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
    $halo.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
    $g.DrawArc($halo, [float]($cx - $r), [float]($cy - $r), [float]($r * 2), [float]($r * 2), -45, 270)
    $halo.Dispose()

    $pen = [System.Drawing.Pen]::new($green, [float](30 * $s))
    $pen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
    $pen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
    $g.DrawArc($pen, [float]($cx - $r), [float]($cy - $r), [float]($r * 2), [float]($r * 2), -45, 270)
    $g.DrawLine($pen, [float]$cx, [float]($cy - $r * 1.42), [float]$cx, [float]($cy - 12 * $s))
    $pen.Dispose()

    $dir = Split-Path -Parent $Path
    if ($dir -and -not (Test-Path $dir)) {
        New-Item -ItemType Directory -Force $dir | Out-Null
    }
    $bmp.Save($Path, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose()
    $bmp.Dispose()
    Write-Host "  $Path"
}

Write-Host "Web icons:"
New-VccIcon -Size 192 -Path (Join-Path $web "icon-192.png")
New-VccIcon -Size 512 -Path (Join-Path $web "icon-512.png")
New-VccIcon -Size 512 -Path (Join-Path $web "icon-maskable-512.png") -GlyphScale 0.8
New-VccIcon -Size 180 -Path (Join-Path $web "apple-touch-icon.png")

Write-Host "Android mipmaps:"
$sizes = @{ "mdpi" = 48; "hdpi" = 72; "xhdpi" = 96; "xxhdpi" = 144; "xxxhdpi" = 192 }
foreach ($key in $sizes.Keys) {
    $size = $sizes[$key]
    New-VccIcon -Size $size -Path (Join-Path $res "mipmap-$key\ic_launcher.png")
    New-VccIcon -Size $size -Path (Join-Path $res "mipmap-$key\ic_launcher_round.png") -Round
}
Write-Host "Done."
