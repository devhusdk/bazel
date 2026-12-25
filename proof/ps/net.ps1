$Lines = [System.Collections.Generic.List[string]]::new()
$Lines.Add("TARGET $env:TARGET")
$Lines.Add("CONFIG_MODE $env:CONFIG_MODE")
$Lines.Add("STAMPED $env:STAMPED")
foreach ($Path in $env:VERSION_FILE, $env:INFO_FILE) {
    if (-not [string]::IsNullOrEmpty($Path) -and [System.IO.File]::Exists($Path)) {
        $Lines.AddRange([System.IO.File]::ReadAllLines($Path))
    }
}
[System.IO.File]::WriteAllLines($env:OUTPUT, $Lines, [System.Text.UTF8Encoding]::new($false))
$Acl = [System.IO.File]::GetAccessControl($env:OUTPUT)
$Acl.SetAccessRule([System.Security.AccessControl.FileSystemAccessRule]::new("Everyone", "Read", "Allow"))
[System.IO.File]::SetAccessControl($env:OUTPUT, $Acl)
exit 0
