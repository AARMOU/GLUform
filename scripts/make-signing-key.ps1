# Creates GLUform's permanent signing key on your own Windows PC. Nothing is uploaded.
# Run once:  powershell -ExecutionPolicy Bypass -File make-signing-key.ps1
$ErrorActionPreference = 'Stop'
$folder = Join-Path ([Environment]::GetFolderPath('MyDocuments')) 'GLUform-signing-key'
if (Test-Path $folder) { throw "A key folder already exists: $folder. Keep using that key. A second key would stop app updates." }

$random = New-Object byte[] 24
$source = [Security.Cryptography.RandomNumberGenerator]::Create()
$source.GetBytes($random)
$password = -join ($random | ForEach-Object { $_.ToString('x2') })

$rsa = [Security.Cryptography.RSA]::Create(3072)
$request = New-Object Security.Cryptography.X509Certificates.CertificateRequest(
    'CN=GLUform', $rsa, [Security.Cryptography.HashAlgorithmName]::SHA256, [Security.Cryptography.RSASignaturePadding]::Pkcs1)
$now = [DateTimeOffset]::UtcNow
$cert = $request.CreateSelfSigned($now.AddDays(-1), $now.AddYears(30))
$bytes = $cert.Export([Security.Cryptography.X509Certificates.X509ContentType]::Pfx, $password)

New-Item -ItemType Directory -Path $folder | Out-Null
[IO.File]::WriteAllBytes((Join-Path $folder 'gluform-signing.p12'), $bytes)
[IO.File]::WriteAllText((Join-Path $folder '1-GLUFORM_KEYSTORE_BASE64.txt'), [Convert]::ToBase64String($bytes))
[IO.File]::WriteAllText((Join-Path $folder '2-GLUFORM_KEYSTORE_PASSWORD.txt'), $password)

Write-Host "Done. Your key is in $folder"
Write-Host 'Add the contents of files 1 and 2 as GitHub Actions secrets with the same names.'
Write-Host 'Then back up this folder somewhere private. Never put it in the repository or a chat.'
