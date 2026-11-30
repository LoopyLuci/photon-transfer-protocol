# Shows, full screen, whichever tile PNG the control file names. capture_m05_photos.py
# writes the path of each new tile into the control file and photographs the Kindle
# while it is on screen. Escape closes the window; it also closes after an hour.
param([Parameter(Mandatory = $true)][string]$ControlFile)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$form = New-Object System.Windows.Forms.Form
$form.Text = 'CGG capture tile'
$form.FormBorderStyle = 'None'
$form.WindowState = 'Maximized'
$form.BackColor = [System.Drawing.Color]::White
$form.TopMost = $true
$form.KeyPreview = $true
$form.Cursor = [System.Windows.Forms.Cursors]::None

$picture = New-Object System.Windows.Forms.PictureBox
$picture.Dock = 'Fill'
$picture.SizeMode = 'Zoom'
$picture.BackColor = [System.Drawing.Color]::White
$picture.Cursor = [System.Windows.Forms.Cursors]::None
$form.Controls.Add($picture)

$script:shown = ''
$poll = New-Object System.Windows.Forms.Timer
$poll.Interval = 150
$poll.Add_Tick({
    try {
        $path = (Get-Content -LiteralPath $ControlFile -Raw -ErrorAction Stop).Trim()
        if ($path -and $path -ne $script:shown -and (Test-Path -LiteralPath $path)) {
            # Read into memory so the PNG file is not locked while it is shown.
            $bytes = [System.IO.File]::ReadAllBytes($path)
            $stream = New-Object System.IO.MemoryStream(, $bytes)
            $image = [System.Drawing.Image]::FromStream($stream)
            $previous = $picture.Image
            $picture.Image = $image
            if ($previous) { $previous.Dispose() }
            $script:shown = $path
        }
    } catch {
        # The control file is rewritten between captures; a read in that window is skipped.
    }
})
$poll.Start()

$form.Add_KeyDown({ if ($_.KeyCode -eq 'Escape') { $form.Close() } })

$lifetime = New-Object System.Windows.Forms.Timer
$lifetime.Interval = 3600000
$lifetime.Add_Tick({ $form.Close() })
$lifetime.Start()

[System.Windows.Forms.Application]::Run($form)
