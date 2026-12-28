Add-Type -AssemblyName System.Drawing
$target = Join-Path $PSScriptRoot "../../../src/se-record.ico"
$writer = [IO.BinaryWriter]::new([IO.File]::Create($target))
try {
    $sizes = @(16, 20, 24, 32, 40, 48, 64, 96, 128, 256)
    $writer.Write([uint16]0)
    $writer.Write([uint16]1)
    $writer.Write([uint16]$sizes.Count)
    $offset = 6 + 16 * $sizes.Count
    $frames = foreach ($size in $sizes) {
        $bmp = [Drawing.Bitmap]::new($size,$size)
        $g = [Drawing.Graphics]::FromImage($bmp)
        $g.SmoothingMode = "AntiAlias"
        $g.ScaleTransform($size/80,$size/80)
        $bg = [Drawing.Drawing2D.GraphicsPath]::new()
        $bg.AddArc(0,0,36,36,180,90)
        $bg.AddArc(44,0,36,36,270,90)
        $bg.AddArc(44,44,36,36,0,90)
        $bg.AddArc(0,44,36,36,90,90)
        $bg.CloseFigure()
        $brush = [Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml("#282242"))
        $g.FillPath($brush,$bg)
        $g.TranslateTransform(8,8)
        function Set-Ink($hex) { $brush.Color=[Drawing.ColorTranslator]::FromHtml($hex) }
        $s=[Drawing.Drawing2D.GraphicsPath]::new()
        $s.AddArc(2,9,16,16,180,90)
        $s.AddArc(46,9,16,16,270,90)
        $s.AddArc(46,39,16,16,0,90)
        $s.AddArc(2,39,16,16,90,90)
        $s.CloseFigure()
        Set-Ink "#FF695E"
        $g.FillPath($brush,$s)
        $g.SetClip($s)
        Set-Ink "#FFF4E1"
        $g.FillRectangle($brush,2,18,60,37)
        Set-Ink "#282242"
        $g.FillRectangle($brush,19,22,26,20)
        $g.FillEllipse($brush,9,22,20,20)
        $g.FillEllipse($brush,35,22,20,20)
        $g.FillPolygon($brush,[Drawing.Point[]]@([Drawing.Point]::new(14,55),[Drawing.Point]::new(18,47),[Drawing.Point]::new(46,47),[Drawing.Point]::new(50,55)))
        Set-Ink "#B8A1FF"
        $g.FillPolygon($brush,[Drawing.Point[]]@([Drawing.Point]::new(18,55),[Drawing.Point]::new(20,50),[Drawing.Point]::new(44,50),[Drawing.Point]::new(46,55)))
        $g.FillRectangle($brush,27,30,10,4)
        foreach ($cx in 19,45) {
            Set-Ink "#FFF4E1"
            $g.FillEllipse($brush,($cx-6),26,12,12)
            Set-Ink "#282242"
            $g.FillEllipse($brush,($cx-2),30,4,4)
        }
        $ms = [IO.MemoryStream]::new()
        $bmp.Save($ms,[Drawing.Imaging.ImageFormat]::Png)
        $writer.Write([byte]($size%256))
        $writer.Write([byte]($size%256))
        $writer.Write([uint16]0)
        $writer.Write([uint16]1)
        $writer.Write([uint16]32)
        $writer.Write([int]$ms.Length)
        $writer.Write([int]$offset)
        $offset += $ms.Length
        ,$ms.ToArray()
        foreach ($obj in @($ms,$s,$bg,$brush,$g,$bmp)) { $obj.Dispose() }
    }
    foreach ($frame in $frames) { $writer.Write([byte[]]$frame) }
} finally { $writer.Dispose() }
