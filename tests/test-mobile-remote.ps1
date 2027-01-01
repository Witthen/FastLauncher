# Tests the actual HTTP server with JVM Android API stubs, no Android SDK or TV required.
# All generated compilation files stay under a uniquely named temporary directory.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$source = Join-Path $root 'launcher/app/src/main/java/com/fastlauncher/tv/MobileRemoteServer.java'
$test = Join-Path $PSScriptRoot 'MobileRemoteServerTest.java'
$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ('fastlauncher-remote-test-' + [guid]::NewGuid().ToString('N'))
[void](New-Item -ItemType Directory -Path $tmp)
$stubs = @{
  'android/content/Context.java'='package android.content; public class Context { public static final String CONNECTIVITY_SERVICE="connectivity"; public Object getSystemService(String key){return null;} }'
  'android/net/ConnectivityManager.java'='package android.net; public class ConnectivityManager {public Network getActiveNetwork(){return null;} public NetworkCapabilities getNetworkCapabilities(Network n){return null;} public LinkProperties getLinkProperties(Network n){return null;} }'
  'android/net/Network.java'='package android.net; public class Network {}'
  'android/net/NetworkCapabilities.java'='package android.net; public class NetworkCapabilities {public static final int TRANSPORT_VPN=4, TRANSPORT_WIFI=1, TRANSPORT_ETHERNET=3; public boolean hasTransport(int t){return false;} }'
  'android/net/LinkAddress.java'='package android.net; public class LinkAddress {public java.net.InetAddress getAddress(){return null;} public int getPrefixLength(){return 0;} }'
  'android/net/LinkProperties.java'='package android.net; public class LinkProperties {public java.util.List<LinkAddress> getLinkAddresses(){return java.util.Collections.emptyList();} }'
  'android/os/Handler.java'='package android.os; public class Handler {public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }'
  'android/os/Looper.java'='package android.os; public class Looper {public static Looper getMainLooper(){return new Looper();} }'
}
try {
  $files = @()
  foreach($entry in $stubs.GetEnumerator()) {
    $path = Join-Path $tmp $entry.Key
    [void](New-Item -ItemType Directory -Force -Path (Split-Path -Parent $path))
    [System.IO.File]::WriteAllText($path,$entry.Value,[System.Text.UTF8Encoding]::new($false))
    $files += $path
  }
  & javac --release 17 -encoding UTF-8 -d $tmp $source $test @files
  if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed' }
  & java -cp $tmp com.fastlauncher.tv.MobileRemoteServerTest
  if ($LASTEXITCODE -ne 0) { throw 'Remote HTTP test failed' }
} finally {
  $resolvedTmp = (Resolve-Path -LiteralPath $tmp).Path
  $expectedRoot = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath())
  if ($resolvedTmp.StartsWith($expectedRoot, [System.StringComparison]::OrdinalIgnoreCase) -and
      (Split-Path -Leaf $resolvedTmp).StartsWith('fastlauncher-remote-test-')) {
    Remove-Item -LiteralPath $resolvedTmp -Recurse -Force
  }
}
