@echo off
cd /d "%~dp0chad_app"
echo Installing (first time takes a few minutes)...
call npm install --legacy-peer-deps
echo Syncing app files into Android...
call npx cap sync android
echo.
echo DONE. Now open the "android" folder in Android Studio:
echo   Build ^> Generate Signed App Bundle / APK ^> APK ^> use your keystore
pause
