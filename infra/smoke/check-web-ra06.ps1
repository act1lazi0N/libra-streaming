#requires -Version 7.0
# RA06.4 browser acceptance: the M29 runner with -Milestone RA06-WEB. It is the RA05 run (same disposable stack;
# e2e/ra03, e2e/ra04 and e2e/ra05 with their evidence), then e2e/ra06: Home's blended row and its play targets, continue
# watching from a card, the watchlist and "not interested" with their pending, error and undo states, and a profile
# switch; it writes web-ra06.json. Requires root clean verify (all three JARs), pnpm install in web/ and ffmpeg.
param([string]$Python = 'python')
$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'check-media-m29.ps1') -Python $Python -Milestone 'RA06-WEB'
