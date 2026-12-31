# Trusted hosted fixture extraction only; never used by production.
param(
    [Parameter(Mandatory=$true)][string]$Archive,
    [Parameter(Mandatory=$true)][string]$Destination
)
$ErrorActionPreference = 'Stop'
try {
    if (![IO.Path]::IsPathFullyQualified($Archive) -or ![IO.Path]::IsPathFullyQualified($Destination)) { throw 'Invalid fixture paths' }
    $zip = Get-Item -LiteralPath $Archive -Force -ErrorAction Stop
    $dir = Get-Item -LiteralPath $Destination -Force -ErrorAction Stop
    if ($zip.PSIsContainer -or ($zip.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        !$dir.PSIsContainer -or ($dir.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        $zip.Name -cne 'llama-b13368-bin-win-cpu-x64.zip' -or $zip.Length -ne 27446602 -or
        $zip.Directory.Name -cne 'downloads' -or $dir.Name -cne 'extracted' -or
        $zip.Directory.Parent.FullName -cne $dir.Parent.FullName -or
        $dir.Parent.Name -cnotmatch '\Asilentexec-native-owned-gguf-[0-9a-f]{32}\z' -or
        @(Get-ChildItem -LiteralPath $dir.FullName -Force).Count -ne 0) {
        throw 'Invalid exact fixture namespace'
    }
    if ((Get-FileHash -LiteralPath $zip.FullName -Algorithm SHA256).Hash.ToLowerInvariant() -cne '6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f') {
        throw 'Exact fixture archive digest mismatch'
    }
    # Scope ACL changes only to this exclusively created empty hosted
    # extraction directory. Public archive is held by the parent. Actual
    # private stage ACL will be separately verified inside Rust.
    $user = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
    $system = [System.Security.Principal.SecurityIdentifier]::new('S-1-5-18')
    if ($null -eq $user -or $user.Value -ceq $system.Value) { throw 'Unexpected hosted owner' }
    $inheritance = [System.Security.AccessControl.InheritanceFlags]::ContainerInherit -bor [System.Security.AccessControl.InheritanceFlags]::ObjectInherit
    $acl = [System.Security.AccessControl.DirectorySecurity]::new()
    $acl.SetOwner($user)
    $acl.SetAccessRuleProtection($true, $false)
    foreach ($sid in @($user,$system)) {
        $rule = [System.Security.AccessControl.FileSystemAccessRule]::new($sid,
            [System.Security.AccessControl.FileSystemRights]::FullControl,
            $inheritance, [System.Security.AccessControl.PropagationFlags]::None,
            [System.Security.AccessControl.AccessControlType]::Allow)
        $acl.AddAccessRule($rule)
    }
    Set-Acl -LiteralPath $dir.FullName -AclObject $acl -ErrorAction Stop
    function Assert-ExactExtractionAcl {
        $actual = Get-Acl -LiteralPath $dir.FullName -ErrorAction Stop
        if (!$actual.AreAccessRulesProtected -or
            $actual.GetOwner([System.Security.Principal.SecurityIdentifier]).Value -cne $user.Value) {
            throw 'Hosted extraction ACL owner/protection differs'
        }
        $rules = @($actual.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))
        if ($rules.Count -ne 2 -or @($rules | Where-Object { $_.IdentityReference.Value -ceq $user.Value }).Count -ne 1 -or
            @($rules | Where-Object { $_.IdentityReference.Value -ceq $system.Value }).Count -ne 1) {
            throw 'Hosted extraction ACL identities differ'
        }
        foreach ($rule in $rules) {
            if ($rule.IsInherited -or $rule.AccessControlType -ne [System.Security.AccessControl.AccessControlType]::Allow -or
                $rule.FileSystemRights -ne [System.Security.AccessControl.FileSystemRights]::FullControl -or
                $rule.InheritanceFlags -ne $inheritance -or
                $rule.PropagationFlags -ne [System.Security.AccessControl.PropagationFlags]::None) {
                throw 'Hosted extraction ACL rules differ'
            }
        }
    }
    Assert-ExactExtractionAcl
    # Already-verified official flat inventory; fixed destination, no overwrite.
    [System.IO.Compression.ZipFile]::ExtractToDirectory($zip.FullName, $dir.FullName, $false)
    Assert-ExactExtractionAcl
} catch {
    exit 1
}
