# PixelDive

**100% on-device AI screen control for Google Pixel Fold**, inspired by OpenAI Skydive and Gemini Live.

PixelDive runs **Gemma 4 (`E2B` or `E4B`)** completely locally on your Pixel's GPU via **LiteRT-LM**, observes your live screen through Android's Accessibility UI tree + on-device screenshots, narrates every step in real time via a **Gemini Live-style glowing overlay**, and lets you steer or stop it at any moment by voice or touch.

---

## Features

- **100% On-Device Inference (Zero Cloud APIs):** Powered by [`litertlm-android`](https://developers.google.com/edge/litert-lm/android) running Apache 2.0 **Gemma 4 E2B (~2.6 GB)** or **Gemma 4 E4B (~3.66 GB)** with GPU OpenCL acceleration, adaptive Multi-Token Prediction (MTP), and LLGuidance constrained JSON decoding.
- **Gemini Live-Style Visible Overlay:**
  - Full-screen animated glowing edge aura (cyan/indigo/violet when active, amber when confirming, emerald when finished, rose on error).
  - Target reticle + tap ripple + floating badge highlighting the exact UI element or coordinate being tapped.
  - Draggable dark-glass status pill with animated waveform orb, live step narration, **MIC** voice steering, **PAUSE/RESUME**, **STOP**, and inline **Allow / Cancel** confirmation cards.
- **Built for Pixel Fold (Cover & Unfolded):** Dynamically reads `WindowManager.currentWindowMetrics` on every step and adapts overlay sizing, two-pane setup UI, and `0–1000` normalized coordinates across fold/unfold transitions.
- **Hybrid & Full Vision Perception:**
  - **Hybrid (Fastest):** Uses pruned Accessibility UI nodes first and automatically attaches a downscaled screenshot via `AccessibilityService.takeScreenshot()` for sparse screens, WebViews, maps, or visual queries.
  - **Always Vision:** Sends a live screenshot + UI tree to Gemma 4's vision encoder on every step.
- **Safety Gate:** Automatically pauses and asks for tap confirmation on the overlay before sensitive actions (Send, Delete, Pay, Buy, or banking/wallet apps).

---

## Quick Start on Your Pixel Fold

### 1. Build & Install the APK
```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. Get a Gemma 4 `.litertlm` Model (Zero Cloud Inference)
Either tap **Get** inside the app on Wi-Fi (downloads directly from Hugging Face `litert-community`), **or** push a model over USB with zero network needed on-device:

```bash
# Fastest loop (~2.6 GB)
adb push gemma-4-E2B-it.litertlm /sdcard/Download/

# Or smarter reasoning for Pixel 11 Pro Fold 16GB RAM (~3.66 GB)
adb push gemma-4-E4B-it.litertlm /sdcard/Download/
```

PixelDive automatically detects `.litertlm` files in `/sdcard/Download/` or app external storage, or you can choose one with **Pick File**.

### 3. Enable Permissions
1. Open **PixelDive** and tap **Enable** on **Accessibility Controller & Overlay** (Settings → Accessibility → PixelDive On-Device Controller).
   - *Note for sideloaded APKs on Android 13+:* If Android greys out the Accessibility toggle, open **App Info → ⋮ (top right) → Allow restricted settings** once, then enable Accessibility.
2. Grant **Microphone** and **Notifications**.
3. Tap **Preload Gemma 4 into Pixel GPU**, then tap **Launch Gemini Live Floating Overlay** or enter a task and tap **Run Task**.

---

## Project Structure

- `app/src/main/java/com/pixeldive/app/llm/Gemma4Engine.kt` — LiteRT-LM GPU+Vision engine with adaptive MTP and constrained JSON Schema decoding.
- `app/src/main/java/com/pixeldive/app/agent/AgentProtocol.kt` — System prompt, JSON schema, foldable coordinate scaling, sensitive-action guard, and fuzzy app launcher.
- `app/src/main/java/com/pixeldive/app/overlay/` — Gemini Live edge aura (`EdgeGlowCanvasView`), animated waveform orb (`GeminiLiveOrbView`), and draggable floating pill (`LiveOverlayController`).
- `app/src/main/java/com/pixeldive/app/accessibility/` — `PixelDiveAccessibilityService` and `ScreenTreeExtractor`.
- `app/src/main/java/com/pixeldive/app/service/AgentForegroundService.kt` — Persistent foreground agent loop & live voice steering.
- `app/src/main/java/com/pixeldive/app/voice/OnDeviceVoiceController.kt` — Android on-device `SpeechRecognizer` + optional local TTS narration.
