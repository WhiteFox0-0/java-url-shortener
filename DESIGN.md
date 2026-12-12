---
name: URL Shortener — Swiss Postal Routing Ledger
description: Matte archival ivory workspace with hairline rules, cobalt postal accents, and live shard/cache telemetry.
colors:
  cobalt: "#1d4ed8"
  cobalt-hover: "#1e40af"
  cobalt-tint: "#eff6ff"
  ivory-ground: "#f8f7f3"
  sheet-white: "#ffffff"
  inset-paper: "#f1efe9"
  border-rule: "#d6d3cb"
  ink: "#111827"
  ink-secondary: "#4b5563"
  vermilion: "#dc2626"
  emerald: "#15803d"
  amber: "#b45309"
typography:
  headline:
    fontFamily: "Public Sans, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif"
    fontSize: "21px"
    fontWeight: 700
    lineHeight: 1.15
    letterSpacing: "-0.025em"
  title:
    fontFamily: "Public Sans, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif"
    fontSize: "15px"
    fontWeight: 700
    lineHeight: 1.3
    letterSpacing: "-0.015em"
  body:
    fontFamily: "Public Sans, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif"
    fontSize: "14px"
    fontWeight: 400
    lineHeight: 1.5
  label:
    fontFamily: "Public Sans, -apple-system, BlinkMacSystemFont, Segoe UI, sans-serif"
    fontSize: "12px"
    fontWeight: 600
    lineHeight: 1.3
  mono:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, Menlo, monospace"
    fontSize: "12.5px"
    fontWeight: 600
    lineHeight: 1.4
rounded:
  sm: "4px"
  md: "6px"
spacing:
  xs: "6px"
  sm: "10px"
  md: "16px"
  lg: "20px"
components:
  button-primary:
    backgroundColor: "{colors.cobalt}"
    textColor: "{colors.sheet-white}"
    rounded: "{rounded.sm}"
    padding: "0 18px"
    height: "38px"
  button-primary-hover:
    backgroundColor: "{colors.cobalt-hover}"
  input-field:
    backgroundColor: "{colors.sheet-white}"
    textColor: "{colors.ink}"
    rounded: "{rounded.sm}"
    padding: "0 11px"
    height: "38px"
  ledger-sheet:
    backgroundColor: "{colors.sheet-white}"
    rounded: "{rounded.md}"
---

## Overview

**Creative North Star: "Swiss Postal Routing Ledger"**

The interface treats shortened URLs as tracked dispatches routed across four physical SQLite shards. Rather than generic dark dashboards or heavy drop shadows, every region sits on crisp white ledger sheets bounded by `1px` hairline rules over a warm ivory ground.

**Key Characteristics:**
- High-contrast operational readability with `Public Sans` for controls and `JetBrains Mono` reserved strictly for short codes and tabular numbers.
- Single-viewport workflow: dispatch links at the top, manage active links on the left, and monitor live shard, LRU cache, Bloom filter, and latency metrics on the right.

## Colors

- **The Cobalt Action Rule.** `#1d4ed8` is reserved for primary dispatch actions, active toggles, short-code badges, and shard fill bars; semantic `#dc2626` appears only on errors and destructive deletes, while `#15803d` marks healthy replicas and cache hit-rate bars.

## Typography

- **The Tabular Data Rule.** All numeric metrics, timestamps, click counts, and short codes apply `font-variant-numeric: tabular-nums` and `JetBrains Mono` so live polling never causes horizontal jitter.

## Layout

Desktop uses a `1380px` max-width container with a full-width dispatch strip above a `1.58fr / 1fr` split workspace, collapsing to a single column at `1080px` and stacking form fields at `640px`.

## Elevation & Depth

- **The Hairline Ledger Rule.** Surfaces use flat `1px solid #d6d3cb` borders and tonal shifts (`#f8f7f3` ground vs `#ffffff` sheet vs `#f1efe9` inset headers) instead of drop shadows.

## Shapes

Compact `4px` radii on inputs, buttons, and badges (`--radius-sm`), `6px` on outer ledger sheets (`--radius-md`), and `999px` only on the topbar health status pill.

## Components

- `btn-primary`: Cobalt `#1d4ed8` dispatch button (`38px` height, `4px` radius).
- `segmented`: Inset `#f1efe9` control with `3px` padding for `302 Temp` / `301 Perm` selection.
- `sheet`: `#ffffff` bordered panel with a `1px` bottom-ruled `.sheet-head`.

## Do's and Don'ts

- Do keep validation errors, `409` alias collisions, and newly shortened copy links inline beneath the dispatch form.
- Do render live backend values from `/api/v1/urls` and `/metrics` directly without synthetic placeholder counts.
- Don't add decorative drop shadows, eyebrow kickers above headings, or non-tabular prose fonts in numeric telemetry cells.
