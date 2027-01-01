// Composes the product tour: a timeline of phone screens with captions and tap marks, rendered frame by frame.
import { copyFileSync, mkdirSync } from "node:fs";
import path from "node:path";
import { chromium } from "playwright";
import type { Point } from "./android.ts";

export type Theme = "light" | "dark";

/** One stretch of the timeline. */
export interface Beat {
  /** PNG of the device's screen. */
  still: Buffer;
  seconds: number;
  caption: string;
  /** The device pixel that a finger taps at the end of the beat. */
  tap?: Point;
  /** Replaces the previous still at once instead of fading. */
  cut: boolean;
}

export interface Rendering {
  theme: Theme;
  framesPerSecond: number;
  /** Renders at half the size. */
  draft: boolean;
  /** Receives numbered PNG frames. */
  directory: string;
}

// The emulator's 720x1600 screen, at two device pixels per CSS pixel. The final video keeps every device pixel.
const devicePixels = 2;
const screen = { width: 360, height: 800 };
const bezel = 7;
const margin = 15;
const captionHeight = 46;
const canvas = { width: screen.width + 2 * margin, height: captionHeight + screen.height + 2 * bezel + 16 };
const fadeSeconds = 0.15;
const tapSeconds = 0.3;

/** The canvas is the page color of gomode.dev, so the video shows no edge there. */
const palettes = {
  light: { canvas: "#f4f8fb", bezel: "#0d2148", text: "#0d2148", tap: "#1d6a96", shadow: "rgb(16 24 40 / 0.22)" },
  dark: { canvas: "#0d1a2b", bezel: "#47607a", text: "#eaf2f8", tap: "#5cc3e6", shadow: "rgb(0 0 0 / 0.55)" },
};

const ease = (value: number) => {
  const t = Math.min(1, Math.max(0, value));
  return t * t * (3 - 2 * t);
};

function stage(theme: Theme): string {
  const palette = palettes[theme];
  return `<!doctype html>
<meta charset="utf-8" />
<style>
  body { margin: 0; overflow: hidden; background: ${palette.canvas}; }
  #caption {
    position: absolute; left: 0; right: 0; top: 0; text-align: center;
    color: ${palette.text}; font: 700 17px/${captionHeight}px "DejaVu Sans", sans-serif;
  }
  #phone {
    position: absolute; left: ${margin - bezel}px; top: ${captionHeight}px;
    width: ${screen.width}px; height: ${screen.height}px; overflow: hidden;
    border: ${bezel}px solid ${palette.bezel}; border-radius: 22px;
    /* It fades out before the canvas ends, which would otherwise cut it into a visible edge. */
    box-shadow: 0 2px 7px ${palette.shadow};
  }
  #phone img { position: absolute; width: 100%; height: 100%; }
  #tap { position: absolute; z-index: 1; width: 44px; height: 44px; margin: -22px; border-radius: 50%; background: ${palette.tap}; }
</style>
<div id="caption"></div>
<div id="phone"><div id="screen"></div><div id="tap"></div></div>`;
}

/** Writes the timeline to numbered PNG frames. */
export async function render(beats: Beat[], { theme, framesPerSecond, draft, directory }: Rendering): Promise<void> {
  mkdirSync(directory, { recursive: true });
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage({ viewport: canvas, deviceScaleFactor: draft ? 1 : devicePixels });
    await page.setContent(stage(theme));
    await page.evaluate(
      async (stills) => {
        const images = stills.map((data) => {
          const image = new Image();
          image.src = `data:image/png;base64,${data}`;
          return image;
        });
        await Promise.all([document.fonts.ready, ...images.map((image) => image.decode())]);
        Object.assign(window, { stills: images });
      },
      beats.map(({ still }) => still.toString("base64")),
    );

    let frame = 0;
    let elapsed = 0;
    let previous = "";
    for (const [index, beat] of beats.entries()) {
      elapsed += beat.seconds;
      // Round the running total, so short beats do not drift.
      const end = Math.round(elapsed * framesPerSecond);
      const count = end - frame;
      for (let step = 0; step < count; step++, frame++) {
        const left = (count - step) / framesPerSecond;
        const state = {
          before: Math.max(0, index - 1),
          after: index,
          fade: beat.cut || index === 0 ? 1 : ease(step / framesPerSecond / fadeSeconds),
          caption: beat.caption,
          tap: beat.tap && left < tapSeconds ? 1 - left / tapSeconds : 0,
          x: (beat.tap?.x ?? 0) / devicePixels,
          y: (beat.tap?.y ?? 0) / devicePixels,
        };
        const name = (number: number) => path.join(directory, `frame-${String(number).padStart(5, "0")}.png`);
        const key = JSON.stringify(state);
        if (key === previous) {
          copyFileSync(name(frame - 1), name(frame));
          continue;
        }
        previous = key;
        await page.evaluate((value) => {
          // The stage has these elements, and the state indexes its stills.
          /* eslint-disable @typescript-eslint/no-non-null-assertion */
          const { stills } = window as unknown as { stills: HTMLImageElement[] };
          const before = stills[value.before]!;
          const after = stills[value.after]!;
          before.style.opacity = "1";
          after.style.opacity = String(value.fade);
          document.getElementById("screen")!.replaceChildren(...(value.fade < 1 ? [before, after] : [after]));
          document.getElementById("caption")!.textContent = value.caption;
          const tap = document.getElementById("tap")!;
          /* eslint-enable @typescript-eslint/no-non-null-assertion */
          tap.style.left = `${value.x}px`;
          tap.style.top = `${value.y}px`;
          tap.style.opacity = String(value.tap && 0.45 * (1 - value.tap));
          tap.style.transform = `scale(${0.4 + value.tap})`;
        }, state);
        await page.screenshot({ path: name(frame) });
      }
    }
  } finally {
    await browser.close();
  }
}
