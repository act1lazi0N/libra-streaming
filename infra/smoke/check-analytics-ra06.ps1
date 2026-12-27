#requires -Version 7.0
# RA06.1-RA06.4 acceptance on the real stack: the M29 runner with -Milestone RA06. The RA03 stack and seed with the
# Analytics bootstrap enabled; infra/smoke/analytics_ra06_engagement.py drives watchlist and "not interested" changes
# through Core, the real core.engagement.v1 topic and Analytics, then the blended list and its play targets with real
# playback progress and with Analytics stopped, and writes analytics-ra06.json. Requires root clean verify (all three
# JARs) and ffmpeg; no browser.
param([string]$Python = 'python')
$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'check-media-m29.ps1') -Python $Python -Milestone 'RA06'
