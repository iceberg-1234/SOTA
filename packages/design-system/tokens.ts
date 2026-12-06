export interface TypographyToken {
  readonly fontFamily: string;
  readonly fontSizePx: number;
  readonly fontWeight: 300 | 400 | 600 | 700;
  readonly lineHeight: number;
  readonly letterSpacingPx: number;
}

const DISPLAY_FONT_STACK =
  '"SF Pro Display", system-ui, -apple-system, BlinkMacSystemFont, "Inter", "Pretendard", sans-serif';
const TEXT_FONT_STACK =
  '"SF Pro Text", system-ui, -apple-system, BlinkMacSystemFont, "Inter", "Pretendard", sans-serif';
const MONO_FONT_STACK =
  '"SF Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';

export const sotaDesignSystem = {
  meta: {
    name: "SOTA-Apple-Design-System",
    version: "1.0.0",
    source: "https://getdesign.md/apple/design-md",
  },
  brand: {
    name: "SOTA",
    variant: "Cobalt Morning",
    assets: {
      logoColorSvg: "assets/brand/sota-logo.svg",
      logoMonochromeSvg: "assets/brand/sota-mark-monochrome.svg",
      logoIcon1024Png: "assets/brand/sota-logo-1024.png",
      xAvatar800Png: "assets/brand/sota-x-avatar-800.png",
      xBanner1500x500Png: "assets/brand/sota-x-banner-1500x500.png",
      socialPreview1280x640Png: "assets/brand/sota-social-preview-1280x640.png",
    },
    logoStops: {
      cobaltStart: "#1D4ED8",
      cobaltMid: "#2563EB",
      skyEnd: "#38BDF8",
      orbWhite: "#FFFFFF",
    },
    clearSpaceRatio: 0.5,
    minSizePx: 16,
  },
  colors: {
    primary: "#0066cc",
    primaryFocus: "#0071e3",
    primaryOnDark: "#2997ff",
    ink: "#1d1d1f",
    body: "#1d1d1f",
    bodyOnDark: "#ffffff",
    bodyMuted: "#cccccc",
    inkMuted80: "#333333",
    inkMuted48: "#7a7a7a",
    dividerSoft: "#f0f0f0",
    hairline: "#e0e0e0",
    canvas: "#ffffff",
    canvasParchment: "#f5f5f7",
    surfacePearl: "#fafafc",
    surfaceTile1: "#272729",
    surfaceTile2: "#2a2a2c",
    surfaceTile3: "#252527",
    surfaceBlack: "#000000",
    surfaceChipTranslucent: "#d2d2d7",
    onPrimary: "#ffffff",
    onDark: "#ffffff",
  },
  fontFamilies: {
    display: DISPLAY_FONT_STACK,
    text: TEXT_FONT_STACK,
    mono: MONO_FONT_STACK,
  },
  typography: {
    heroDisplay: {
      fontFamily: DISPLAY_FONT_STACK,
      fontSizePx: 56,
      fontWeight: 600,
      lineHeight: 1.07,
      letterSpacingPx: -0.28,
    },
    displayLg: {
      fontFamily: DISPLAY_FONT_STACK,
      fontSizePx: 40,
      fontWeight: 600,
      lineHeight: 1.1,
      letterSpacingPx: 0,
    },
    displayMd: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 34,
      fontWeight: 600,
      lineHeight: 1.47,
      letterSpacingPx: -0.374,
    },
    lead: {
      fontFamily: DISPLAY_FONT_STACK,
      fontSizePx: 28,
      fontWeight: 400,
      lineHeight: 1.14,
      letterSpacingPx: 0.196,
    },
    leadAiry: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 24,
      fontWeight: 300,
      lineHeight: 1.5,
      letterSpacingPx: 0,
    },
    tagline: {
      fontFamily: DISPLAY_FONT_STACK,
      fontSizePx: 21,
      fontWeight: 600,
      lineHeight: 1.19,
      letterSpacingPx: 0.231,
    },
    bodyStrong: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 17,
      fontWeight: 600,
      lineHeight: 1.24,
      letterSpacingPx: -0.374,
    },
    body: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 17,
      fontWeight: 400,
      lineHeight: 1.47,
      letterSpacingPx: -0.374,
    },
    denseLink: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 17,
      fontWeight: 400,
      lineHeight: 2.41,
      letterSpacingPx: 0,
    },
    caption: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 14,
      fontWeight: 400,
      lineHeight: 1.43,
      letterSpacingPx: -0.224,
    },
    captionStrong: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 14,
      fontWeight: 600,
      lineHeight: 1.29,
      letterSpacingPx: -0.224,
    },
    buttonLarge: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 18,
      fontWeight: 300,
      lineHeight: 1.0,
      letterSpacingPx: 0,
    },
    buttonUtility: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 14,
      fontWeight: 400,
      lineHeight: 1.29,
      letterSpacingPx: -0.224,
    },
    finePrint: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 12,
      fontWeight: 400,
      lineHeight: 1.0,
      letterSpacingPx: -0.12,
    },
    microLegal: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 10,
      fontWeight: 400,
      lineHeight: 1.3,
      letterSpacingPx: -0.08,
    },
    navLink: {
      fontFamily: TEXT_FONT_STACK,
      fontSizePx: 12,
      fontWeight: 400,
      lineHeight: 1.0,
      letterSpacingPx: -0.12,
    },
  } satisfies Record<string, TypographyToken>,
  rounded: {
    none: "0px",
    xs: "5px",
    sm: "8px",
    md: "11px",
    lg: "18px",
    pill: "9999px",
    full: "9999px",
  },
  spacing: {
    xxs: "4px",
    xs: "8px",
    sm: "12px",
    md: "17px",
    lg: "24px",
    xl: "32px",
    xxl: "48px",
    section: "80px",
  },
  elevation: {
    flat: "none",
    softHairline: "1px solid rgba(0, 0, 0, 0.08)",
    backdropFrosted: "saturate(180%) blur(20px)",
    productShadow: "3px 5px 30px 0 rgba(0, 0, 0, 0.22)",
  },
  breakpointsPx: {
    smallPhone: 419,
    phone: 640,
    largePhone: 735,
    tabletPortrait: 833,
    tabletLandscape: 1023,
    smallDesktop: 1068,
    desktop: 1440,
  },
} as const;
