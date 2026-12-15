# StatusLine

## Phone settings

The user opens StatusLine to find out whether the existing status bar has room for 3 readings. The first screen shows the master switch, the actual reading from each counter and a way to check placement on this phone. Below 960 dp, settings fit in 1 column capped at 560 dp. Wider screens use 2 columns capped at 1184 dp together. Android's status and navigation bars keep their normal space.

The chosen direction places a compact instrument panel above a short settings list. A dashboard of charts consumed space without answering the placement question. A setup wizard slowed routine access to the switch. The guided check has its own screen and remembers the current step across app switches.

Use Android's installed Roboto for text and tabular monospaced numerals for counters. Use 32 sp for the screen title, 20–32 sp for live numbers, 16 sp for actions and 13–15 sp for supporting text. Every control has a target of at least 48 dp. Use 8 dp gaps within an action group and 24 dp between sections. The verb and an icon or value communicate state alongside color.

| Role | Color |
| --- | --- |
| Canvas | #101A23 |
| Panel | #172C35 |
| Secondary surface | #213640 |
| Text | #F3F6F2 |
| Supporting text | #B6C9CA |
| Action and live values | #83E2CA |
| Attention | #FFD598 |

The on-device check asks for 3 observations. Each answer records what the user saw. A failed check turns off the row. A system counter with missing access displays 2 dashes. Test patterns belong exclusively in debug calibration. The live display draws only the requested text.

## Android implementation

Use platform scroll containers, text, switches and buttons. Each settings destination displays the same heading, evidence and local actions. The live preview reads the latest monitor state. Settings never start a second continuous sampler. Apply text size, spacing and baseline changes to the current display configuration. Update controls when returning from Android permission screens.

Use native window insets to keep the settings screen clear of the actual cutout and system controls. Inspection of status-bar pixels belongs to the independently measured overlay and the manual guide. Preserve local reports without collecting screen contents or app names.

The visual references are Android's [switch](https://developer.android.com/reference/android/widget/Switch), [window insets](https://developer.android.com/reference/android/view/WindowInsets) and [font scaling guidance](https://developer.android.com/about/versions/14/features#non-linear-font-scaling). The palette excludes pink and magenta.
