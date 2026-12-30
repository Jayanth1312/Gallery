# Android video export. Keep the dependency jars outside the staged Java sources.
$cache="$root/.tools/media3"
New-Item -ItemType Directory -Force $cache,./media3 | Out-Null
$lock=@(Get-Content "$android/media3.sha256" | Where-Object {$_ -notmatch 'kotlin-stdlib-'})
$lock+=Get-Content "$root/gallery/media3.sha256"
$consumerRules = @()
$mediaJars=foreach($line in $lock) {
    $sha,$url=$line -split '\s+'
    $name=Split-Path $url -Leaf
    $archive="$cache/$name"
    if(!(Test-Path $archive) -or (Get-FileHash $archive).Hash -ne $sha){
        curl.exe -fsSL --retry 2 $url -o $archive
        if((Get-FileHash $archive).Hash -ne $sha){throw "Checksum mismatch for $name"}
    }
    if($name.EndsWith('.aar')){
        $dest="$out/media3/$name.jar"
        $zip=[IO.Compression.ZipFile]::OpenRead($archive)
        try {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($zip.GetEntry('classes.jar'),$dest,$true)
            $rules=$zip.GetEntry('proguard.txt')
            if ($Release -and $rules) {
                $config="$out/media3/$name.pro"
                [IO.Compression.ZipFileExtensions]::ExtractToFile($rules,$config,$true)
                $consumerRules+=@('--pg-conf',$config)
            }
        }
        finally {$zip.Dispose()}
        if($name.StartsWith('media3-effect-')){
            tar -xf $archive -C ./media3 'res/*'
        }
        if($name.StartsWith('media3-exoplayer-')){
            tar -xf $archive -C ./media3 'res/*'

        }
        $dest
    } else {$archive}
}
& "$tools/aapt2.exe" compile --dir ./media3/res -o ./media3/exo.zip
$resourceArgs+=@('--extra-packages','androidx.media3.exoplayer:androidx.media3.effect','./media3/exo.zip')
'AndroidX Media3, AndroidX Concurrent, ExifInterface, Annotation, Kotlin, coroutines and Guava are distributed under Apache 2.0. See ZXing-LICENSE.txt.' | Set-Content ./assets/Media3-NOTICE.txt
