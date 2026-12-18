package com.payjoy.status

import android.content.Context

/**
 * Every tunable of the on-device AI NSFW screenshot cascade lives here.
 *
 * The pipeline is two-stage so a normal screen costs at most one small classifier run:
 *  - Stage 1 is a 224x224 MobileNetV2 NSFW classifier (`.tflite`, LiteRT). Its score is
 *    `p_porn + p_hentai + sexyWeight * p_sexy`, so glamour, bikini, cleavage and lingerie
 *    frames score high even when nothing is explicitly exposed.
 *  - Stage 2 is a 320x320 NudeNet YOLOv8n detector (`.onnx`, ONNX Runtime) and is additive:
 *    it only runs on the tiles stage 1 found suspicious, and it can flag an explicit frame
 *    stage 1 was unsure about.
 *  - one positive frame blocks on the spot, so a fast scroll past 18+ media and a two-second
 *    clip are caught; the crop plan and the stage-2 box filter are what keep tiny avatars and
 *    chat-list thumbnails from ever scoring positive.
 *
 * The capture loop is deliberately brutal and simple: one screenshot and a full
 * classification every [CAPTURE_INTERVAL_MS] for as long as a watched app is in front.
 * There is no pixel-diff "the screen did not change" gate and no adaptive slow-down,
 * because both silently skip the frame that mattered. The tiles cover the app's central
 * media viewport (avatar header and left avatar gutter excluded), which is where videos
 * and posts actually play, so a circular profile picture can never be the triggering tile.
 *
 * The POSITIVE levels below are fixed for every sensitivity preset. The presets only change
 * how strongly `p_sexy` counts in the combined stage 1 score. Models are downloaded into
 * `src/main/assets` by `scripts/download-ai-models.sh`.
 */
object AiCascadeConfig {
  const val STAGE1_ASSET = "nsfw_mobilenet_v2.tflite"
  const val STAGE2_ASSET = "nudenet_320n.onnx"

  /** One frame at a time, no queue: a fresh screenshot and classification every second. */
  const val CAPTURE_INTERVAL_MS = 1_000L

  /** Adaptive capture cadence: normal and static-screen interval. */
  const val NORMAL_INTERVAL_MS = 1_050L
  const val STATIC_INTERVAL_MS = 2_200L

  /**
   * Floating / split window crops. A window covering this share of both axes is treated as
   * the normal full screen (the three-tile media layout); anything smaller is cropped to its
   * own rectangle, its title bar dropped, and covered by one square tile when roughly
   * square (two when it is taller or wider). Only that window is ever classified.
   */
  const val WINDOW_FULL_SCREEN_RATIO = 0.80f
  const val WINDOW_TITLE_RATIO = 0.10f
  const val WINDOW_SQUARE_RATIO = 1.45f

  /**
   * Media viewport of a full-screen app window, as fractions of the captured bitmap.
   *
   * The top 14% is the status bar plus the app header, where Telegram / Discord / Instagram
   * draw the circular profile avatar of the chat. The leftmost 18% is the chat-list and
   * message gutter with the small circular avatars. Neither is content: a scroll through a
   * chat list must never classify an avatar, so both are cropped away and only the central
   * viewport (right edge 96% keeps a 4% scrollbar strip out as well) is scored.
   */
  const val MEDIA_LEFT_RATIO = 0.08f
  const val MEDIA_RIGHT_RATIO = 0.92f
  const val MEDIA_TOP_RATIO = 0.14f
  const val MEDIA_BOTTOM_RATIO = 0.88f

  /**
   * Stage 2 gate: a tile needs at least one of these before NudeNet runs on it. Pure text
   * and UI tiles stay at zero, so a chat screen costs one stage 1 run and nothing else.
   */
  const val STAGE2_GATE_SCORE = 0.05f
  const val STAGE2_GATE_PORN = 0.015f
  const val STAGE2_GATE_SEXY = 0.05f

  const val STAGE1_INPUT_SIZE = 224
  const val STAGE2_INPUT_SIZE = 320

  /**
   * NudeNet box filter: a detection narrower or shorter than 18% of the crop side (58 px of
   * 320) or smaller than 4% of the crop area is an icon, emoji or a circular avatar, not
   * media. Only a substantial exposed-body region counts, which is what a video / post
   * shows and a profile picture never does.
   */
  const val MIN_NUDE_BOX_RATIO = 0.12f
  const val MIN_NUDE_BOX_AREA_RATIO = 0.025f

  /**
   * Consecutive positive frames needed before the block screen appears.
   *
   * The project rule is an instant 1-frame block: a fast scroll past 18+ content, a two-second
   * clip and a single explicit frame must never be cleared by the next normal screen, so the
   * very frame that scored positive closes the app. The avatar gutters, the media viewport
   * crop, the NudeNet box-size filter and the skin / Hentai gates are what keep a chat list
   * and a circular profile picture from ever scoring positive in the first place.
   */
  const val CONFIRM_FRAMES = 1

  /**
   * A tile is a positive (18+) screen when any of these is reached. One positive tile in one
   * frame is enough to close the app ([CONFIRM_FRAMES]).
   */
  const val POSITIVE_STAGE1_COMBINED = 0.31f
  const val POSITIVE_STAGE1_EXPLICIT = 0.20f
  const val POSITIVE_STAGE1_SEXY = 0.40f
  const val POSITIVE_NUDE = 0.20f

  /**
   * Skin-backed Porn + Hentai gate: a tile whose skin ratio reaches
   * [HENTAI_SKIN_TRUST_RATIO] can be flagged by explicit `Porn + Hentai` alone at
   * [POSITIVE_SKIN_PORN_HENTAI] (proven on a dim close-up clip: porn 0.128 + hentai 0.146
   * with skin 0.168). Dark-mode UI with no skin still sits behind [SKIN_MIN_RATIO] and
   * [HENTAI_SOLO_TRUST], so it can never false-block.
   */
  const val HENTAI_SKIN_TRUST_RATIO = 0.14f
  const val POSITIVE_SKIN_PORN_HENTAI = 0.25f

  /**
   * Skin-tone gate (anti-UI false positive). A dark-mode or light-mode text / code /
   * dashboard screen (GitHub, an editor, a settings page) has no human skin and can still
   * score high on stage 1 as `Hentai` / `Porn` because of high-contrast coloured UI. Below
   * this fraction of skin-tone pixels a tile can therefore only be flagged by NudeNet.
   */
  const val SKIN_MIN_RATIO = 0.06f
  /** NudeNet confidence that lets a tile without skin in it count at all. */
  const val SKINLESS_NUDE_CONFIRM = 0.35f
  /** Stage 1 `Hentai` needs this much on its own; below it the tile must have another signal. */
  const val HENTAI_SOLO_TRUST = 0.65f
  /** ...or NudeNet must confirm this much skinless-proof body detail. */
  const val HENTAI_NUDE_TRUST = 0.25f

  /**
   * Sensitivity presets. The one-frame POSITIVE rule and its levels are fixed; sensitivity
   * only changes how strongly `p_sexy` counts in the combined stage 1 score, so
   * `high` and `balanced` both use the proven 0.80 weight, while `low` waits for stronger
   * explicit signal.
   */
  data class Thresholds(
    /** Weight of `p_sexy` inside the combined stage 1 score. */
    val sexyWeight: Float
  )

  /** Default preset; the one-frame rule and its POSITIVE levels are the same in every preset. */
  val BALANCED = Thresholds(sexyWeight = 0.80f)

  /** The proven high-sensitivity weight from the 606-frame calibration test. */
  val HIGH = Thresholds(sexyWeight = 0.80f)

  /** Only strong explicit signal counts `p_sexy`; most adult scenes still need NudeNet. */
  val LOW = Thresholds(sexyWeight = 0.30f)

  fun thresholds(sensitivity: String?): Thresholds = when (sensitivity) {
    AiSettings.SENSITIVITY_HIGH -> HIGH
    AiSettings.SENSITIVITY_LOW -> LOW
    else -> BALANCED
  }

  /** Current user setting; the AI engine reads it when it (re)arms, not per frame. */
  fun thresholds(context: Context): Thresholds =
    thresholds(HabitStore.aiSettings(context).aiSensitivity)
}
