# DESIGN.md - Sanepo Download Manager

## Design Read
Reading this as: Precision Multi-Segment Download Console & Media Grabber for Android power users who want full PC-IDM control without ads, in a crisp technical-instrument workstation aesthetic, dial ENERGY 2 / RHYTHM 2 / MOTION 1.

## Dials & Levers
Dial: ENERGY 2 / RHYTHM 2 / MOTION 1
- **ENERGY 2:** Anchored by a crisp live throughput telemetry strip on the Downloads workspace, multi-segment byte-block progress meters inside every active transfer, and an immediate detected-media grabber tray inside the Browser tab.
- **RHYTHM 2:** Varied composition across screens (top speed telemetry strip + expandable multi-segment task cards on Tab 1; edge-to-edge web viewport + floating bottom grabber tray on Tab 2; structured category filter chips + scheduler/network rules on Tab 3), never repeating uniform hero+card templates.
- **MOTION 1:** Motion strictly communicates real byte transfer progress (segment bars advancing, progress bar filling while fetching web pages or downloading). Zero decorative bounce/fade/pulse loops.
- **One Accent Rule:** Deep Steel Cobalt (`#0B5ED7` Light / `#4FA3FF` Dark) reserved strictly for primary interactive actions, active tab indicator, and active download stream segments.
- **Identity Motif:** Real-time segmented byte map visualizer bar (`SegmentProgressView`, 1-16 parallel chunk lanes filling independently just like PC IDM), engraved 1dp instrument frames, and `monospace` tabular metrics strictly on live speeds (`KB/s`), byte counts, ETAs, and SHA-256 digests.

## Color Palette (Core Neutrals + Steel Cobalt Accent + 3 Telemetry States)
- **Light Mode (Daylight Workstation):**
  - Neutral Canvas: `#F3F5F8`
  - Surface / Card: `#FFFFFF`
  - Keycap / Elevated Input: `#E7ECF2`
  - Instrument Border (`>= 3:1` non-text contrast): `#5A6577`
  - Subtle Divider: `#CBD3DF`
  - Primary Ink: `#111827`
  - Secondary Ink: `#475569`
  - Accent Fill: `#0B5ED7` with `#FFFFFF` Ink
  - Accent Ink on Light: `#0B5ED7`
  - Live / Completed: `#146C34` (`#E5F5EB` well)
  - Paused / Waiting: `#9A5B00` (`#FEF6E2` well)
  - Error / Expired Link: `#B91C1C` (`#FDECEC` well)
- **Dark Mode (Night Console):**
  - Neutral Canvas: `#0C1017`
  - Surface / Card: `#141A24`
  - Keycap / Elevated Input: `#1D2533`
  - Instrument Border (`>= 3:1` non-text contrast): `#64748B`
  - Subtle Divider: `#293345`
  - Primary Ink: `#F1F5F9`
  - Secondary Ink: `#A8B3C5`
  - Accent Fill: `#4FA3FF` with `#08111E` Ink
  - Accent Ink on Dark: `#6BB4FF`
  - Live / Completed: `#4ADE80` (`#11281E` well)
  - Paused / Waiting: `#FBBF24` (`#29200D` well)
  - Error / Expired Link: `#F87171` (`#2F1418` well)

## Typography & Radii Scale
- **Display & Actions:** `sans-serif-condensed` / `sans-serif-medium` for dense file titles without truncation clipping.
- **Tabular Telemetry Only:** `monospace` for byte counters, download speeds, segment counts (`8/8 segmen`), and SHA-256 fingerprints.
- **Radii:** `4dp` segment cells, `6dp` status chips & queue badges, `12dp` task cards & dialog wells, `>= 48dp` minimum tap target across all buttons and icon controls.
