# Diagnostic-only derivative of exact official extractor. Tiny sealed data ZIP only.
param(
    [Parameter(Mandatory=$true)][string]$Archive,
    [Parameter(Mandatory=$true)][string]$Destination
)
$ErrorActionPreference = 'Stop'
$stage = 'ENTRY'
try {
    Write-Output 'EXTRACTOR_DIAG_ENTRY'
    $stage = 'PATHS'
    if (![IO.Path]::IsPathFullyQualified($Archive) -or ![IO.Path]::IsPathFullyQualified($Destination)) { throw 'Invalid fixture paths' }
    $zip = Get-Item -LiteralPath $Archive -Force -ErrorAction Stop
    $dir = Get-Item -LiteralPath $Destination -Force -ErrorAction Stop
    if ($zip.PSIsContainer -or ($zip.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        !$dir.PSIsContainer -or ($dir.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        $zip.Name -cne 'llama-b13368-bin-win-cpu-x64.zip' -or $zip.Length -ne 260 -or
        $zip.Directory.Name -cne 'downloads' -or $dir.Name -cne 'extracted' -or
        $zip.Directory.Parent.FullName -cne $dir.Parent.FullName -or
        $dir.Parent.Name -cnotmatch '\Asilentexec-native-owned-gguf-[0-9a-f]{32}\z' -or
        @(Get-ChildItem -LiteralPath $dir.FullName -Force).Count -ne 0) {
        throw 'Invalid exact fixture namespace'
    }
    Write-Output 'EXTRACTOR_DIAG_PATHS_PASS'
    $stage = 'ARCHIVE_SHA'
    if ((Get-FileHash -LiteralPath $zip.FullName -Algorithm SHA256).Hash.ToLowerInvariant() -cne '13d737fcf138a35d5bd1c70c5f40929437f9c3b7638775e77b57ad7aab1143dc') {
        throw 'Exact fixture archive digest mismatch'
    }
    Write-Output 'EXTRACTOR_DIAG_ARCHIVE_SHA_PASS'
    $stage = 'OWNER_SID'
    # Scope ACL changes only to this exclusively created empty hosted
    # extraction directory. Public archive is held by the parent. Actual
    # private stage ACL will be separately verified inside Rust.
    $user = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
    $system = [System.Security.Principal.SecurityIdentifier]::new('S-1-5-18')
    if ($null -eq $user -or $user.Value -ceq $system.Value) { throw 'Unexpected hosted owner' }
    Write-Output 'EXTRACTOR_DIAG_OWNER_SID_PASS'
    $stage = 'ACL_DESCRIPTOR'
    $inheritance = [System.Security.AccessControl.InheritanceFlags]::ContainerInherit -bor [System.Security.AccessControl.InheritanceFlags]::ObjectInherit
    $stage = 'ACL_DESCRIPTOR_NEW'
    $acl = [System.Security.AccessControl.DirectorySecurity]::new()
    $stage = 'ACL_DESCRIPTOR_OWNER'
    $acl.SetOwner($user)
    $stage = 'ACL_DESCRIPTOR_PROTECT'
    $acl.SetAccessRuleProtection($true, $false)
    $stage = 'ACL_DESCRIPTOR_RULE'
    foreach ($sid in @($user,$system)) {
        $rule = [System.Security.AccessControl.FileSystemAccessRule]::new($sid,
            [System.Security.AccessControl.FileSystemRights]::FullControl,
            $inheritance, [System.Security.AccessControl.PropagationFlags]::None,
            [System.Security.AccessControl.AccessControlType]::Allow)
        $acl.AddAccessRule($rule)
    }
    Write-Output 'EXTRACTOR_DIAG_ACL_DESCRIPTOR_PASS'
    $stage = 'ACL_SET'
    Set-Acl -LiteralPath $dir.FullName -AclObject $acl -ErrorAction Stop
    Write-Output 'EXTRACTOR_DIAG_ACL_SET_PASS'
    function Assert-ExactExtractionAcl {
        $phase = $script:stage
        $script:stage = "${phase}_READ"
        $actual = Get-Acl -LiteralPath $dir.FullName -ErrorAction Stop
        $script:stage = "${phase}_OWNER"
        if (!$actual.AreAccessRulesProtected -or
            $actual.GetOwner([System.Security.Principal.SecurityIdentifier]).Value -cne $user.Value) {
            throw 'Hosted extraction ACL owner/protection differs'
        }
        $script:stage = "${phase}_IDENTITIES"
        $rules = @($actual.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))
        if ($rules.Count -ne 2 -or @($rules | Where-Object { $_.IdentityReference.Value -ceq $user.Value }).Count -ne 1 -or
            @($rules | Where-Object { $_.IdentityReference.Value -ceq $system.Value }).Count -ne 1) {
            throw 'Hosted extraction ACL identities differ'
        }
        $script:stage = "${phase}_RULES"
        foreach ($rule in $rules) {
            if ($rule.IsInherited -or $rule.AccessControlType -ne [System.Security.AccessControl.AccessControlType]::Allow -or
                $rule.FileSystemRights -ne [System.Security.AccessControl.FileSystemRights]::FullControl -or
                $rule.InheritanceFlags -ne $inheritance -or
                $rule.PropagationFlags -ne [System.Security.AccessControl.PropagationFlags]::None) {
                throw 'Hosted extraction ACL rules differ'
            }
        }
    }
    $stage = 'ACL_PRECHECK'
    Assert-ExactExtractionAcl
    Write-Output 'EXTRACTOR_DIAG_ACL_PRECHECK_PASS'
    $stage = 'DOTNET_EXTRACT'
    # Already-verified official flat inventory; fixed destination, no overwrite.
    [System.IO.Compression.ZipFile]::ExtractToDirectory($zip.FullName, $dir.FullName, $false)
    Write-Output 'EXTRACTOR_DIAG_DOTNET_EXTRACT_PASS'
    $stage = 'ACL_POSTCHECK'
    Assert-ExactExtractionAcl
    Write-Output 'EXTRACTOR_DIAG_ACL_POSTCHECK_PASS'
    Write-Output 'EXTRACTOR_DIAG_PASS'
} catch {
    # Classify only fixed exception categories; no messages, paths or stack.
    $exception = $_.Exception
    $category = 'OTHER'
    for ($depth = 0; $depth -lt 5 -and $null -ne $exception; $depth++) {
        if ($exception -is [System.UnauthorizedAccessException]) { $category = 'UNAUTHORIZED'; break }
        if ($exception -is [System.Security.SecurityException]) { $category = 'SECURITY'; break }
        if ($exception -is [System.Management.Automation.CommandNotFoundException]) { $category = 'COMMAND_MISSING'; break }
        if ($exception -is [System.MissingMethodException]) { $category = 'METHOD_MISSING'; break }
        if ($exception -is [System.TypeLoadException]) { $category = 'TYPE_LOAD'; break }
        if ($exception -is [System.IO.IOException]) { $category = 'IO'; break }
        if ($exception -is [System.ArgumentException]) { $category = 'ARGUMENT'; break }
        if ($exception -is [System.Management.Automation.MethodInvocationException]) { $category = 'METHOD_INVOCATION' }
        $exception = $exception.InnerException
    }
    Write-Output "EXTRACTOR_DIAG_FAIL $stage $category"
    exit 1
}
