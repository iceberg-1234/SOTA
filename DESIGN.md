---
version: 1.0.0
name: SOTA-Apple-Design-System
source: getdesign.md/apple/design-md
description: SOTA's official design system for product introduction pages, documentation, and X Build-in-Public content visuals. Retains SOTA's Cobalt Morning Horizon Orb strictly as the standalone brand mark while applying the Apple design system (edge-to-edge alternating light/dark tiles, SF Pro Display & SF Pro Text with negative display tracking, 17px editorial body copy, zero decorative UI gradients, and a single Action Blue #0066cc interactive accent) across all UI surfaces.

brand:
  name: "SOTA"
  logo-color: "assets/brand/sota-logo.svg"
  logo-monochrome: "assets/brand/sota-mark-monochrome.svg"
  logo-icon-1024: "assets/brand/sota-logo-1024.png"
  social-x-avatar: "assets/brand/sota-x-avatar-800.png"
  social-x-banner: "assets/brand/sota-x-banner-1500x500.png"
  social-og-preview: "assets/brand/sota-social-preview-1280x640.png"
  mark-clear-space: "0.5x mark diameter on all sides"
  mark-min-size: 16px
  cobalt-morning-stops:
    start: "#1D4ED8"
    mid: "#2563EB"
    end: "#38BDF8"

colors:
  primary: "#0066cc"
  primary-focus: "#0071e3"
  primary-on-dark: "#2997ff"
  ink: "#1d1d1f"
  body: "#1d1d1f"
  body-on-dark: "#ffffff"
  body-muted: "#cccccc"
  ink-muted-80: "#333333"
  ink-muted-48: "#7a7a7a"
  divider-soft: "#f0f0f0"
  hairline: "#e0e0e0"
  canvas: "#ffffff"
  canvas-parchment: "#f5f5f7"
  surface-pearl: "#fafafc"
  surface-tile-1: "#272729"
  surface-tile-2: "#2a2a2c"
  surface-tile-3: "#252527"
  surface-black: "#000000"
  surface-chip-translucent: "#d2d2d7"
  on-primary: "#ffffff"
  on-dark: "#ffffff"

typography:
  hero-display:
    fontFamily: "SF Pro Display, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 56px
    fontWeight: 600
    lineHeight: 1.07
    letterSpacing: -0.28px
  display-lg:
    fontFamily: "SF Pro Display, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 40px
    fontWeight: 600
    lineHeight: 1.1
    letterSpacing: 0px
  display-md:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 34px
    fontWeight: 600
    lineHeight: 1.47
    letterSpacing: -0.374px
  lead:
    fontFamily: "SF Pro Display, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 28px
    fontWeight: 400
    lineHeight: 1.14
    letterSpacing: 0.196px
  lead-airy:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 24px
    fontWeight: 300
    lineHeight: 1.5
    letterSpacing: 0px
  tagline:
    fontFamily: "SF Pro Display, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 21px
    fontWeight: 600
    lineHeight: 1.19
    letterSpacing: 0.231px
  body-strong:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 17px
    fontWeight: 600
    lineHeight: 1.24
    letterSpacing: -0.374px
  body:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 17px
    fontWeight: 400
    lineHeight: 1.47
    letterSpacing: -0.374px
  dense-link:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 17px
    fontWeight: 400
    lineHeight: 2.41
    letterSpacing: 0px
  caption:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 1.43
    letterSpacing: -0.224px
  caption-strong:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 14px
    fontWeight: 600
    lineHeight: 1.29
    letterSpacing: -0.224px
  button-large:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 18px
    fontWeight: 300
    lineHeight: 1.0
    letterSpacing: 0px
  button-utility:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 1.29
    letterSpacing: -0.224px
  fine-print:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 12px
    fontWeight: 400
    lineHeight: 1.0
    letterSpacing: -0.12px
  micro-legal:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 10px
    fontWeight: 400
    lineHeight: 1.3
    letterSpacing: -0.08px
  nav-link:
    fontFamily: "SF Pro Text, system-ui, -apple-system, BlinkMacSystemFont, Inter, sans-serif"
    fontSize: 12px
    fontWeight: 400
    lineHeight: 1.0
    letterSpacing: -0.12px

rounded:
  none: 0px
  xs: 5px
  sm: 8px
  md: 11px
  lg: 18px
  pill: 9999px
  full: 9999px

spacing:
  xxs: 4px
  xs: 8px
  sm: 12px
  md: 17px
  lg: 24px
  xl: 32px
  xxl: 48px
  section: 80px

components:
  button-primary:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.on-primary}"
    typography: "{typography.body}"
    rounded: "{rounded.pill}"
    padding: 11px 22px
  button-secondary-pill:
    backgroundColor: "transparent"
    borderColor: "{colors.primary}"
    textColor: "{colors.primary}"
    typography: "{typography.body}"
    rounded: "{rounded.pill}"
    padding: 11px 22px
  button-dark-utility:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.on-dark}"
    typography: "{typography.button-utility}"
    rounded: "{rounded.sm}"
    padding: 8px 15px
  button-pearl-capsule:
    backgroundColor: "{colors.surface-pearl}"
    textColor: "{colors.ink-muted-80}"
    typography: "{typography.caption}"
    rounded: "{rounded.md}"
    padding: 8px 14px
  button-store-hero:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.on-primary}"
    typography: "{typography.button-large}"
    rounded: "{rounded.pill}"
    padding: 14px 28px
  button-icon-circular:
    backgroundColor: "{colors.surface-chip-translucent}"
    textColor: "{colors.ink}"
    rounded: "{rounded.full}"
    size: 44px
  text-link:
    backgroundColor: transparent
    textColor: "{colors.primary}"
    typography: "{typography.body}"
  text-link-on-dark:
    backgroundColor: transparent
    textColor: "{colors.primary-on-dark}"
    typography: "{typography.body}"
  global-nav:
    backgroundColor: "{colors.surface-black}"
    textColor: "{colors.on-dark}"
    typography: "{typography.nav-link}"
    height: 44px
  sub-nav-frosted:
    backgroundColor: "{colors.canvas-parchment}"
    textColor: "{colors.ink}"
    typography: "{typography.tagline}"
    height: 52px
  product-tile-light:
    backgroundColor: "{colors.canvas}"
    textColor: "{colors.ink}"
    typography: "{typography.display-lg}"
    rounded: "{rounded.none}"
    padding: 80px
  product-tile-parchment:
    backgroundColor: "{colors.canvas-parchment}"
    textColor: "{colors.ink}"
    typography: "{typography.display-lg}"
    rounded: "{rounded.none}"
    padding: 80px
  product-tile-dark:
    backgroundColor: "{colors.surface-tile-1}"
    textColor: "{colors.on-dark}"
    typography: "{typography.display-lg}"
    rounded: "{rounded.none}"
    padding: 80px
  store-utility-card:
    backgroundColor: "{colors.canvas}"
    textColor: "{colors.ink}"
    typography: "{typography.body-strong}"
    rounded: "{rounded.lg}"
    padding: 24px
  footer:
    backgroundColor: "{colors.canvas-parchment}"
    textColor: "{colors.ink-muted-80}"
    typography: "{typography.fine-print}"
    padding: 64px
---

# SOTA Design System (Cobalt Morning Brand + Apple Editorial System)

This document defines the visual language for all SOTA product introduction pages, documentation sites, and X Build-in-Public content visuals. Implementation tokens and styles live in `packages/design-system/tokens.css` and `packages/design-system/tokens.ts`.

---

## 1. Brand Boundary: Cobalt Morning Logo vs. Apple Surface Chrome

1. **Logo-Only Exception (`Cobalt Morning`)**:
   - SOTA's **Cobalt Morning Horizon Orb** (`assets/brand/sota-logo.svg`) is the sole element in the system that carries a color gradient (`#1D4ED8 -> #2563EB -> #38BDF8` with layered white horizon planes, WCAG AAA `8.8:1` contrast).
   - Treat the full-color squircle icon like a physical product artifact resting on the page: give it at least `0.5x` of its own width in surrounding whitespace, and apply the single system product shadow (`rgba(0, 0, 0, 0.22) 3px 5px 30px`) only when the app icon floats as a hero object.
   - Inside the `44px` `#000000` global navigation bar or small monochrome contexts (`16px–24px`), use `assets/brand/sota-mark-monochrome.svg` rendered in `#ffffff` (`{colors.on-dark}`) or `#1d1d1f` (`{colors.ink}`).
2. **Apple System Everywhere Else**:
   - Never leak the Cobalt Morning gradient onto buttons, section backgrounds, cards, borders, or text.
   - Outside the brand mark, every page is a museum-gallery stack of **flat, edge-to-edge tiles** alternating `#ffffff` (Pure White), `#f5f5f7` (Parchment), and `#272729` (Near-Black Tile 1), with **one single interactive color**: Action Blue `#0066cc` (`#2997ff` for inline text links on dark tiles).

---

## 2. Color Rules

- **Interactive Accent**:
  - `{colors.primary}` (`#0066cc`): Every primary pill button, ghost pill border/text, and inline link on light canvases. No secondary accent color exists.
  - `{colors.primary-focus}` (`#0071e3`): `2px solid` keyboard focus ring (`outline-offset: 2px`).
  - `{colors.primary-on-dark}` (`#2997ff`): Inline text links and callout labels on `#272729` / `#000000` dark surfaces only (never use on white/parchment).
- **Surfaces**:
  - `{colors.canvas}` (`#ffffff`) and `{colors.canvas-parchment}` (`#f5f5f7`): Alternate between white and parchment for light sections; use `#ffffff` cards (`1px solid #e0e0e0`) on `#f5f5f7` grids, or `#f5f5f7` quiet containers on `#ffffff` canvases.
  - `{colors.surface-tile-1}` (`#272729`), `{colors.surface-tile-2}` (`#2a2a2c`), `{colors.surface-tile-3}` (`#252527`): Dark editorial bands for architecture diagrams, latency benchmarks, and POV smart-glass demos.
  - `{colors.surface-black}` (`#000000`): Reserved strictly for the `44px` global nav bar and embedded POV video frames.
- **Text**:
  - `{colors.ink}` (`#1d1d1f`) for headlines and body on light surfaces; `{colors.ink-muted-48}` (`#7a7a7a`) for captions, metadata, and footnotes.
  - `{colors.body-on-dark}` (`#ffffff`) and `{colors.body-muted}` (`#cccccc`) on dark tiles.

---

## 3. Typography Rules

- **Font Stack**:
  - Display (`>= 19px`): `"SF Pro Display", system-ui, -apple-system, BlinkMacSystemFont, "Inter", "Pretendard", sans-serif`
  - Text / UI (`< 19px`): `"SF Pro Text", system-ui, -apple-system, BlinkMacSystemFont, "Inter", "Pretendard", sans-serif`
  - Code / Structured Output (`[SKILL_ID | slot=val]`): `"SF Mono", ui-monospace, Menlo, Consolas, monospace`
- **Strict Weight Ladder (`300 / 400 / 600 / 700` — Weight `500` Is Forbidden)**:
  - Display & Section Headlines: `600` (Semibold), never `500` or heavy `800/900`.
  - Body Copy: `17px` (never `16px`), weight `400`, line-height `1.47`, letter-spacing `-0.374px`.
  - Airy Leads & Hero Store Buttons: rare weight `300` (`24px` lead-airy, `18px` hero button).
- **Negative Display Tracking**:
  - Apply tight tracking (`-0.28px` on `56px` hero display; `-0.374px` on `34px` section heads and `17px` body) for the signature calm, authoritative cadence. Never apply negative tracking at `12px` or smaller.

---

## 4. Layout, Radii, Elevation & Micro-Interactions

- **Section Rhythm**:
  - Full-bleed tiles use `{rounded.none}` (`0px`) and `{spacing.section}` (`80px` vertical padding on desktop, `48px` on mobile). The surface color shift (`#ffffff` <-> `#272729` <-> `#f5f5f7`) acts as the section divider without horizontal rules.
  - Container max-widths: `980px` for editorial/storytelling sections; `1440px` for multi-column feature grids (`20px–24px` gutter).
- **Radius Grammar (Do Not Mix)**:
  - `0px`: Full-bleed section tiles.
  - `8px` (`{rounded.sm}`): Dark utility buttons, inline media thumbnails.
  - `18px` (`{rounded.lg}`): Feature/utility cards (`24px` internal padding, `1px solid #e0e0e0` hairline, zero drop-shadow).
  - `9999px` (`{rounded.pill}`): Primary `#0066cc` action pills (`11px 22px`), ghost secondary pills, option chips, search inputs.
- **Single Shadow Rule**:
  - Never apply `box-shadow` to cards, buttons, or text.
  - The only shadow in the system is `3px 5px 30px 0 rgba(0, 0, 0, 0.22)`, reserved exclusively for hardware renders, Android phone frames, or the standalone SOTA Cobalt Morning squircle artifact resting on a surface.
- **Press Interaction & Touch Targets**:
  - Every interactive button scales subtly on press (`:active { transform: scale(0.95); }`) rather than shifting background gradients.
  - Maintain `>= 44x44px` minimum touch targets on primary actions and icon controls.

---

## 5. X (Build-in-Public) Content Frame Guidelines

When composing `16:9` (`1600x900` / `1200x675`) or `1:1` (`1080x1080`) visual cards for English X posts:
1. Choose **one** flat canvas per card: `{colors.canvas-parchment}` (`#f5f5f7`) for architecture comparisons, or `{colors.surface-tile-1}` (`#272729`) for POV camera frame + spoken output callouts.
2. Place `sota-logo.svg` (`32px–40px`) + `SOTA` (`{typography.caption-strong}`) quietly in a corner with generous `48px` outer frame padding.
3. Lead with one `{typography.display-lg}` (`40px / 600`) headline (`<= 8 words`) and let the real POV frame or before/after TTS comparison occupy `>= 60%` of the frame.
4. Always write complete English `ALT` text when posting to X, and pair spoken TTS audio with open captions (`>= 24px` high-contrast subtitle strip).
