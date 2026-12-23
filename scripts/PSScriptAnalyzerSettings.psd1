# Used by CI: Invoke-ScriptAnalyzer -Path scripts -Settings scripts/PSScriptAnalyzerSettings.psd1
@{
    Severity     = @('Error', 'Warning')
    # These are interactive command-line tools whose output is meant for a person at a terminal, so
    # Write-Host is the right cmdlet. Nothing here produces data for another command to consume.
    ExcludeRules = @('PSAvoidUsingWriteHost')
}
