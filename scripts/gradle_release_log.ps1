# Capture the Gradle-side cause in the exception instead of reporting only exit code 1.
function Invoke-LunarisReleaseGradle {
    param([Parameter(Mandatory)][string]$Executable, [Parameter(Mandatory)][string[]]$Arguments,
          [Parameter(Mandatory)][string]$Log)
    $command = (Get-Command $Executable -CommandType Application -ErrorAction Stop).Source
    $null = [IO.Directory]::CreateDirectory((Split-Path -Parent $Log))
    $writer = [IO.StreamWriter]::new($Log, $false, [Text.UTF8Encoding]::new($false))
    $code = -1
    try {
        # Windows PowerShell may represent redirected stderr as ErrorRecord, even for
        # normal JVM warnings. Echo both streams live, using the native exit status.
        $ErrorActionPreference = 'Continue'
        & $command @Arguments 2>&1 | ForEach-Object {
            $line = [string]$_
            $writer.WriteLine($line)
            Write-Host $line
        }
        $code = $LASTEXITCODE
    } finally { $writer.Dispose() }
    if ($code -ne 0) {
        $what = Select-String -LiteralPath $Log -SimpleMatch '* What went wrong:' -Context 0,10 |
            Select-Object -Last 1
        if ($what) {
            $cause = @($what.Context.PostContext | Where-Object { $_ -and $_ -notmatch '^\* (Try|Exception|Get more help)' } | Select-Object -First 7)
        } else {
            $cause = @(Get-Content -LiteralPath $Log -Encoding UTF8 -Tail 10)
        }
        throw ("Gradle release failed ({0}).{1}{2}{1}Full Gradle log: {3}" -f $code, [Environment]::NewLine, ($cause -join [Environment]::NewLine), $Log)
    }
}

