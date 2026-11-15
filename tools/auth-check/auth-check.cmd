@echo off
rem Verification de l'authentification seule (Init) de parcours NeoLoad convertis en k6.
rem   auth-check.cmd "<dossier du projet NeoLoad>" "<parcours 1>" ["<parcours 2>" ...]
rem Resultats : %TEMP%\neoload-k6-authcheck\<parcours>\ (traces.txt, k6.log) et auth-results.tsv.
rem Chaque parcours fait une vraie connexion avec la premiere ligne de son fichier d'utilisateurs ;
rem la serie s'arrete si Okta refuse un mot de passe (401 sur /idp/idx/).
setlocal
set "HERE=%~dp0"
set "JAR=%HERE%..\..\dist\neoload-k6-gui.jar"
set "JAVA=%LOCALAPPDATA%\Programs\NeoLoad 2026.2\jre\bin\java.exe"
set "JAVAC=%USERPROFILE%\.jdks\openjdk-27.0.1.0.3\bin\javac.exe"
set "OUT=%TEMP%\neoload-k6-authcheck"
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
"%JAVA%" -Dfile.encoding=UTF-8 -cp "%OUT%\classes;%JAR%" AuthCheck run "%PROJECT%" "%OUT%" "%LOCALAPPDATA%\Programs\k6\k6.exe" %ARGS%
