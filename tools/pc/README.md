Session-start checklist (fast + cheap):
1. Push these scripts to <AOD_ROOT>\scripts\
2. Run decompile-all.ps1 (background, ~10 min). Meanwhile do task 14 (doesn't need it).
3. Iterate with: deploy.ps1 -Apk x.apk   then   aodtest.ps1 -From home / -From lock
4. Grep decompiles on disk ($Src\<pkg>) with Select-String, never jadx --single-class again.
5. Build Xposed modules in the cloud workspace (javac + stubs + dx + apktool, ~10 s), not Gradle on the PC.
