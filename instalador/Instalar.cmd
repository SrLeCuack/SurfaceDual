@echo off
rem Surface Dual: doble clic para comprobar el equipo e instalar. No cambia nada sin preguntar.
cd /d "%SystemRoot%"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0instalar.ps1" %*
rem Solo si fallo antes de pedir permiso (la ventana elevada ya pausa sola al acabar); sin esto, Windows pedia Intro dos veces.
if errorlevel 1 pause
