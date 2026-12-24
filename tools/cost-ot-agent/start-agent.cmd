@echo off
rem Chay Cost OT agent thu nho (cua so minimize). Da co agent dang chay thi ban moi tu thoat.
cd /d "%~dp0"
start "CostOT-Agent" /min node "%~dp0agent.js"
