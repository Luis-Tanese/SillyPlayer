@echo off
setlocal
if not defined SILLYPLAYER_WSL_DISTRO set "SILLYPLAYER_WSL_DISTRO=Ubuntu-24.04"
where wsl.exe >nul 2>&1
if errorlevel 1 (
    echo Install WSL 2 with wsl --install -d Ubuntu-24.04, then open Ubuntu once. 1>&2
    exit /b 1
)
pushd "%~dp0" || exit /b 1
wsl.exe --distribution "%SILLYPLAYER_WSL_DISTRO%" --exec bash scripts/build-wsl.sh %*
set "result=%errorlevel%"
popd
exit /b %result%
