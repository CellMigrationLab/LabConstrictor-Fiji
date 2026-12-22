# Install the Fiji plugin

Run the tools of your LabConstrictor apps from Fiji (ImageJ). One menu entry lists every installed app: you pick a tool, fill in a normal Fiji dialog, and the results open as image windows, outlines, tables and Log lines. The tools run in the app's own Python, so Fiji needs no Python setup.

![Fiji after running the StarDist2D app: nuclei outlined on the open image, a label image and a table of the objects](https://raw.githubusercontent.com/CellMigrationLab/LabConstrictor-Fiji/main/docs/img/fiji-stardist.png)

## What you need

- [Fiji](https://fiji.sc), the current download. The older "Stable" version for Java 8 does not work: it lacks Appose, a component the plugin needs.
- At least one LabConstrictor app that works in Fiji. The [App Centre](https://cellmigrationlab.github.io/LabConstrictor-Site/apps/?host=fiji) lists them. Installing the app and installing this plugin are separate steps: the app's installer registers the app on your computer, and that is how the plugin finds it.

You do not need Java, Maven or Python of your own.

## Install

The plugin installs from the LabConstrictor update site, with Fiji's own Updater. The current version is `v0.1.0-alpha.11`.

1. **Remove an older copy.** If you installed the plugin by hand before, close Fiji and delete every `labconstrictor-fiji` jar from Fiji's `plugins` folder. If you used the script instead, delete the folder `scripts/Plugins/LabConstrictor/`.
2. **Open the Updater.** In Fiji, choose **Help > Update...** (not **Help > Update ImageJ...**, which replaces a part of Fiji and can make the Updater report a conflict).
3. **Add the update site.** Click **Manage Update Sites**, then **Add Unlisted Site**. In the new row, enter the name `LabConstrictor` and the URL `https://sites.imagej.net/LabConstrictor/`. Click **Apply and Close**.
4. **Install.** The Updater now lists the plugin's jar. Click **Apply Changes**.
5. **Restart Fiji.** Close Fiji and start it again.

> [!NOTE]
> **Updating.** Choose **Help > Update...** and click **Apply Changes**. Fiji then installs the newest version of the plugin, and any other updates it lists, and removes the old version.

### Install without the update site

Use this when Fiji cannot reach the internet. Fiji does not update a copy that you install this way.

1. **Download the plugin.** Get [`labconstrictor-fiji-v0.1.0-alpha.11.jar`](https://github.com/CellMigrationLab/LabConstrictor-Fiji/releases/download/v0.1.0-alpha.11/labconstrictor-fiji-v0.1.0-alpha.11.jar). Newer versions, when there are any, are on the [Releases page](https://github.com/CellMigrationLab/LabConstrictor-Fiji/releases).
2. **Put it into Fiji's `plugins` folder.** Move the file into the `plugins` folder of your Fiji itself, not into a subfolder: `Fiji.app/plugins/`, or `Fiji/plugins/` in the current Linux and Windows downloads. Remove any older `labconstrictor-fiji` jar from that folder. On macOS, `Fiji.app` opens as an app: right-click it and choose **Show Package Contents** to see the `plugins` folder.
3. **Restart Fiji.** To update, repeat these steps with the newer file.

> [!TIP]
> **Without the jar.** The same release has `labconstrictor-fiji-script-v0.1.0-alpha.11.zip`. Unzip it so that the script `LabConstrictor_Tools.groovy` and its `lib` folder both sit in `scripts/Plugins/LabConstrictor/` of your Fiji (`Fiji.app/` or `Fiji/`). The menu entry is then **Plugins > LabConstrictor > LabConstrictor Tools** (no dots). Install the jar or the script, not both, or the menu lists the entry twice. Running a tool from a macro needs the jar.

## Open it

1. Open an image in Fiji.
2. Choose **Plugins > LabConstrictor > LabConstrictor Tools...**
3. Pick an app, then a tool. A list with only one entry is skipped.
4. Fill in the dialog and press **OK**. Hover over a label marked **ⓘ** to read what the setting means.

![The dialog Fiji shows for a tool: image, model and detection settings, with Back, OK and Cancel buttons](https://raw.githubusercontent.com/CellMigrationLab/LabConstrictor-Fiji/main/docs/img/fiji-dialog.png)

When the run ends, the same dialog opens again with the values you used, ready for the next run. Change what you need and press **OK** again, or press **Cancel** when you are done. **< Back** takes you one step back: from the dialog to the list of tools, and from there to the list of apps.

> [!TIP]
> **Good to know.**
>
> - Each image input has a chooser for an open image and an "(or file)" field. If you give both, the file is used. After a run the "(or file)" field is empty again, so the next run uses the open image.
> - Results open as image windows, a Results table, outlines or points on the image, or lines in the Log window.
> - The files a tool writes go to a folder under `~/.labconstrictor/results`. Only the newest 20 result folders are kept, older ones are deleted automatically: save a result image from Fiji, or copy the folder, to keep it.
> - A progress bar shows while a tool runs, and the Log window shows the tool's progress messages (at most one every 10 seconds). After a minute without news, the Log says the tool is still running. A small window shows the tool's latest progress line: press its **Cancel** button to stop the run (**Esc** works too, while a Fiji window has the focus).
> - After every run, the Log window shows a terminal command and a Python snippet that repeat the run outside Fiji.
> - While the dialog is open you cannot use other Fiji windows. To zoom or open another image, press **Cancel**, then start the tool from the menu again. The plugin remembers the app and tool you used last.
> - A pixel-size setting follows the image's calibration until you type a value.

## Check that it worked

1. Install the [Playground](https://cellmigrationlab.github.io/LabConstrictor-Site/apps/labconstrictor-playground/) app.
2. In Fiji, choose **Plugins > LabConstrictor > LabConstrictor Tools...**
3. Pick **LabConstrictor Playground**, then its **Feature tour** tool.
4. Leave every field as it is and press **OK**. The tool makes its own small demo image.

You should get a label image, tables, and the message "Found 16 blob(s)".

## If something does not work

- **No menu entry.** Restart Fiji. If the entry is still missing, choose **Help > Update...** and check under **Manage Update Sites** that `LabConstrictor` is ticked. If you installed by hand, the jar must be directly in the `plugins` folder of Fiji (`Fiji.app/plugins/` or `Fiji/plugins/`).
- **The menu entry is there twice, or Fiji keeps an old version.** An older copy is still installed. Close Fiji, delete every `labconstrictor-fiji` jar from the `plugins` folder and the folder `scripts/Plugins/LabConstrictor/`, start Fiji, then choose **Help > Update...** and install the plugin again.
- **The Updater reports a conflict about `ij-1.54p.jar`, or a similar `ij` file.** That file is not the one Fiji ships, usually because of **Help > Update ImageJ...**. In the Updater, choose to update that file: this puts Fiji's own version back.
- **"No LabConstrictor apps are registered".** No LabConstrictor app is installed yet. Install one, then start the tool again.
- **An app is missing from the list.** The Log window says why: the app may not offer its tools in Fiji, it may have been installed with an old installer (install its newest version), or it may need a newer version of this plugin (the Log names the version to get).
- **A run fails.** The error dialog shows the tool's error and where the log file is: `~/.labconstrictor/logs/labconstrictor.log`.
- **The pixel-size field was cleared and the run was refused.** The image has no usable calibration, and the plugin never guesses one: type the pixel size. Choose the image first, then type the value. Typing exactly the number the field already shows does not count as your own value (Fiji does not report it as a change), so the field still follows the image you pick next.
- **You want to know which apps are found.** The `doctor` command of an app's Python shows which apps are registered and why one might be skipped: see [Check an installed app](https://cellmigrationlab.github.io/LabConstrictor-Site/guides/tools-install/#check-an-installed-app).
- **You want to report a bug.** Open an [issue](https://github.com/CellMigrationLab/LabConstrictor-Fiji/issues) with what you ran and what you saw.

Every rule the plugin follows, and how to run a tool from a macro: [Fiji plugin reference](https://cellmigrationlab.github.io/LabConstrictor-Site/guides/fiji-reference/). Source code and issues: [LabConstrictor-Fiji](https://github.com/CellMigrationLab/LabConstrictor-Fiji).
