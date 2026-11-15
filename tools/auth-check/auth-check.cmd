@echo off
rem Rejeu k6 de parcours NeoLoad convertis, hors de NeoLoad.
rem   auth-check.cmd "<dossier du projet NeoLoad>" "<parcours 1>" ["<parcours 2>" ...]        authentification seule (Init)
rem   auth-check.cmd full "<dossier du projet NeoLoad>" "<parcours 1>" [...]                 parcours complet, 1 iteration
rem Resultats : %TEMP%\neoload-k6-authcheck\<parcours>\ (traces.txt, k6.log) et auth-results.tsv.
rem Ce sont de vraies connexions (1re ligne du fichier d'utilisateurs) ; en mode full, les Actions font de vraies
rem operations sur l'environnement vise. La serie s'arrete si Okta refuse un mot de passe (401 sur /idp/idx/).
setlocal
set "HERE=%~dp0"
set "JAR=%HERE%..\..\dist\neoload-k6-gui.jar"
set "JAVA=%LOCALAPPDATA%\Programs\NeoLoad 2026.2\jre\bin\java.exe"
set "JAVAC=%USERPROFILE%\.jdks\openjdk-27.0.1.0.3\bin\javac.exe"
set "OUT=%TEMP%\neoload-k6-authcheck"
set "MODE=run"
if /i "%~1"=="full" set "MODE=full"
if /i "%~1"=="full" shift
if not exist "%OUT%\classes" mkdir "%OUT%\classes"
"%JAVAC%" --release 21 -encoding UTF-8 -nowarn -cp "%JAR%" -d "%OUT%\classes" "%HERE%AuthCheck.java" || exit /b 1
set "PROJECT=%~1"
shift
set ARGS=
:next
if "%~1"=="" goto run
set ARGS=%ARGS% "%~1"
shift
goto next
:run
"%JAVA%" -Dfile.encoding=UTF-8 -cp "%OUT%\classes;%JAR%" AuthCheck %MODE% "%PROJECT%" "%OUT%" "%LOCALAPPDATA%\Programs\k6\k6.exe" %ARGS%
