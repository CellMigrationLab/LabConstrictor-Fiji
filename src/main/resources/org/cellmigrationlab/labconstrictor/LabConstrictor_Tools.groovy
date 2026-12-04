// Fiji > Plugins > LabConstrictor : run ANY installed LabConstrictor app's tools.
//
//   registry JSON  ->  chooser dialogs  ->  tool schema (cached JSON)  ->  SciJava module items  ->  Fiji's own input harvester
//   -> Appose Java client (bundled with Fiji)  ->  `python -m labconstrictor_tools serve` in the app's interpreter  ->  typed results
//
// There is no application-specific code here. Discovery needs no Python: ~/.labconstrictor/apps/*.json (+ *.schema.json).
// Automated tests plug in through `hooks` (see test_harness.groovy); in normal use every hook is a no-op.
#@ ModuleService moduleService

import groovy.json.JsonSlurper
import groovy.transform.Field
import ij.IJ
import ij.ImagePlus
import ij.WindowManager
import ij.io.FileSaver
import ij.measure.ResultsTable
import ij.Macro
import ij.plugin.frame.Recorder
import ij.process.ColorProcessor
import ij.process.FloatProcessor
import org.apposed.appose.Service
import org.scijava.module.DefaultMutableModule
import org.scijava.module.DefaultMutableModuleInfo
import org.scijava.module.DefaultMutableModuleItem
import org.scijava.module.MutableModuleInfo
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// ---- constants (limits, timeouts, intervals): every number the script depends on is named and explained here
@Field final String JOB_DIR_KEY = "_job_dir"     // reserved input: host-owned directory for outputs
@Field final String TOOL_PREFIX = "lc:"          // task names the worker serves: "lc:<tool id>"
@Field final List<Integer> SUPPORTED_PROTOCOLS = [1]   // schema protocol versions this script understands

// timeouts and polling
@Field final String CANCELLED_AFTER_KILL = "cancelled (worker stopped)"   // the status after a Cancel the tool ignored (same words as the Napari form)
@Field final String HELP_MARKER = "\u24D8"   // ⓘ after the label of an input with a description (Tools #147): SciJava shows the description on hover; its dialog allows no click or focus help
@Field final String BACK_TEXT = "< Back"         // the button beside OK and Cancel that goes one window back: the form -> the tool chooser -> the app chooser
@Field final String BUTTON_ROW = "OptionPane.buttonArea"   // the name Swing gives the row of OK and Cancel of an option pane (BasicOptionPaneUI and the looks built on it)
@Field final Object BACK = new Object()          // what a chooser returns after Back (never an entry of it)
@Field final String ESC_HINT =" (press Esc to cancel)"   // after every status line of a running tool: the dialog is gone, and Esc is the only way to stop it (issue #56)
@Field final List<String> SCRUBBED_ENV = ["PYTHONHOME", "VIRTUAL_ENV", "CONDA_PREFIX", "QT_PLUGIN_PATH"]   // variables of the host's environment the worker must not inherit (PYTHONPATH is always set)
@Field final int CANCEL_GRACE_MS = 3000          // how long a tool gets to honour Cancel before its worker is killed
@Field final int EXIT_WAIT_MS = 10000            // how long a worker gets to exit after its input is closed, then it is killed: the 10 s the worker itself promises (conformance.json limits.worker_close_timeout_s; Tools docs/PROTOCOL.md)
@Field final int LOOKUP_TIMEOUT_MS = 60000       // a ChoicesFrom lookup that has not answered by then is cancelled and its worker is thrown away (conformance.json limits.lookup_timeout_s, a default not yet confirmed)
@Field final int CANCEL_POLL_MS = 50             // while a task runs: how often Esc, the harness's cancel time and the task status are looked at
@Field final int OUTPUTS_WAIT_MS = 10000         // after a task reads COMPLETE (or any end): how long the client gets to publish its outputs and say so (it sets the status first, then fills the outputs)
@Field final int KILL_SETTLE_MS = 10000          // after a worker was killed: how long its task gets to report the end (the client notices the dead process on a thread of its own)
@Field final int EXIT_POLL_MS = 100              // while a closed worker exits: how often it is looked at
@Field final int CATALOG_TIMEOUT_S = 30          // how long the app's interpreter gets to name its unit catalog (it only imports the standard library)
@Field final int MAX_LINKED_FIELDS = 8           // pixel-size fields of one tool that report the person's edits (one callback each: LCModule.edited0 ... edited7)
@Field final String LIB_PACKAGE = "org/cellmigrationlab/labconstrictor/lib/"   // where the helper sources are inside the jar (src/main/resources/.../lib)
@Field final String LIB_ENV = "LC_FIJI_LIB"      // a folder that holds the helper sources instead (tests, development)
@Field final String LIB_FOLDER = "lib"           // the helper sources next to a loose script: <folder of the script>/lib
@Field final String CALIBRATION_KEY = "_calibration"   // reserved input: the per-axis pixel size with its provenance (tools never see it)

// limits on what is kept, shown or sent
@Field final long LOG_MAX_BYTES = 1_000_000L     // the log file is rotated (to .log.1) above this size
@Field final int LOG_BACKUPS = 5                 // rotated copies kept (.log.1 newest ... .log.5 oldest), like labconstrictor_tools.log
@Field final int MAX_KEPT_LINES = 500            // worker output and progress events kept per run (the log has the rest)
// Progress in the Log window: the status bar is overwritten by other ImageJ messages and the dialog is gone, so a long run looked frozen (tester report).
@Field final long PROGRESS_LOG_MS = 10000L   // a changed progress message goes to the Log window at most this often (system property lc.fiji.progress_log_ms, read at each use)
@Field final long HEARTBEAT_MS = 60000L      // no progress message for this long: the Log window says the tool still runs (lc.fiji.heartbeat_ms; a CPU epoch can take minutes)
@Field final Map progressLog = [lastLogged: 0L, lastMessage: null, lastNews: 0L, tool: ""]   // what the Log window was last told for the running tool (one run at a time)
@Field final int LOG_WORKER_LINES = 40           // last worker lines copied into the log when a task does not complete
@Field final int OUTCOME_WORKER_LINES = 60       // last worker lines kept in the outcome (and the run record)
@Field final int DIALOG_WORKER_LINES = 8         // last worker lines shown in the error dialog
@Field final int DIALOG_LINE_CHARS = 300         // longer worker lines are cut in the error dialog (it must not outgrow the screen)
@Field final int RGB_BIT_DEPTH = 24              // ImageJ's colour images: saved as a trailing axis of RGB_SAMPLES
@Field final int RGB_SAMPLES = 3                 // red, green, blue
@Field final long MAX_EXPORT_BYTES = 4L * 1024 * 1024 * 1024   // an open image larger than this (all planes, channels and samples) is not written for the worker (same limit as the Napari form)
@Field final double BYTES_PER_GB = 1024.0d * 1024.0d * 1024.0d
@Field final String IMPORT_FAILED_MARKER = "cannot import tool module"   // what the worker prints last on stderr when it exits with code 3 for a tool module that cannot be imported (labconstrictor_tools.log.IMPORT_FAILED_MARKER)
@Field final String NOT_FINITE_TEXT = "(not a finite number)"   // how a null in a numeric result reads (PROTOCOL.md: null = not a finite number)
@Field final int MAX_CHANNELS = 1000             // upper bound of the "channel" field of a PickChannel image
@Field final int MAX_REGION_OBJECTS = 65535      // labels of the region image (16 bit)
@Field final int MAX_SHAPES = 50000              // outlines shown on the image
@Field final int MAX_MANAGER_SHAPES = 1000       // outlines also listed in the ROI Manager (it gets very slow with more)

// numeric conventions
@Field final double PIXEL_CENTRE = 0.5d          // ImageJ coordinates: pixel i spans [i, i+1), so the centre of pixel i is i + 0.5; tools send integer pixel centres
@Field final double FRAME_DOWNSAMPLE = 1.0d      // exported pixels per full-resolution pixel: Fiji writes the image as it is (SPEC_WRONG_SCIENCE 1.1.2)
@Field final String SIZE_MISMATCH_TEXT = "'%s' is %d x %d but '%s' was exported as %d x %d; shown at the pixel origin, not aligned"   // conformance.json messages.size_mismatch
@Field final String REFUSAL_SELECTION_PLANES = "selection_mixed_planes"   // host-internal code of conformance.json host_internal_codes (1.2.5)
@Field final List<String> PLANE_KEYS = ["t", "z"]   // optional columns / properties of a points or outlines result that name a plane (SPEC_WAVE2 1.5)
@Field final double FLOAT_STEP = 0.0001d         // step of a float field in the dialog
@Field final double SINGULAR_TOLERANCE = 1e-9d   // an alignment matrix whose determinant is below this (relative) cannot be inverted
@Field final double MIN_REFERENCE_SUM = 1e-9d    // keeps relativeDifference finite when the reference warp is empty
@Field final double NANOS_PER_SECOND = 1e9d
@Field final double MS_PER_SECOND = 1000.0d

// unix permission bits tested by the trust rules
@Field final int MODE_OTHERS_WRITE = 02      // writable by others
@Field final int MODE_STICKY = 01000         // in a directory: only the owner of a file may replace it

// worker exit codes (POSIX shell convention: 128 + signal; Windows: NTSTATUS) that crashHint explains
@Field final List<Long> EXIT_KILLED = [-9L, 137L]                    // SIGKILL (the OOM killer)
@Field final List<Long> EXIT_SEGFAULT = [-11L, 139L, 3221225477L, -1073741819L]    // SIGSEGV / access violation (Windows: 0xC0000005, unsigned in Python, signed in Java)
@Field final long EXIT_IMPORT_FAILED = 3L                            // the serve command's own code for "tool module failed to import"

// ---- calibration (docs/SPEC_WRONG_SCIENCE.md section 2): units come from the conformance catalog, unknown is a value
// The built-in copy of the catalog: used only when the app's own Tools has no conformance module (see useUnitCatalog); tests/unit_checks.groovy compares it with conformance.json.
@Field final Map UNIT_CATALOG_FALLBACK = [
    wrong_science: [calibration: [
        length_units: [
            nm: [um_per_unit: 0.001d, symbols: ["nm"], words: ["nanometer", "nanometers", "nanometre", "nanometres"]],
            um: [um_per_unit: 1.0d, symbols: ["um", "\u00b5m", "\u03bcm"], words: ["micron", "microns", "micrometer", "micrometers", "micrometre", "micrometres"]],
            mm: [um_per_unit: 1000.0d, symbols: ["mm"], words: ["millimeter", "millimeters", "millimetre", "millimetres"]],
            cm: [um_per_unit: 10000.0d, symbols: ["cm"], words: ["centimeter", "centimeters", "centimetre", "centimetres"]],
            m: [um_per_unit: 1000000.0d, symbols: ["m"], words: ["meter", "meters", "metre", "metres"]],
            angstrom: [um_per_unit: 0.0001d, symbols: ["\u00c5", "\u212b"], words: ["angstrom", "angstroms"]],
        ],
        micro_sign_spellings: ["\u00b5", "\u03bc", "u"],
        damaged_micro_prefix: "\ufffd",
        anisotropy_tolerance: [relative_to_larger: 0.001d],
        default_resolution_dpi: [values: [72, 96], per_cm: [28.35, 37.8], tolerance_relative: 0.005d, units: ["INCH", "CENTIMETER"]],
    ]],
    messages: [
        calibration_required: [template: "'{param}' needs a value: '{of}' has no pixel size. Enter it in um."],
        calibration_unknown_tooltip: [template: "not calibrated: '{of}' has no pixel size"],
        unit_damaged_warning: [template: "unit text '{unit}' is damaged; enter the pixel size"],
        pixels_not_square_warning: [template: "pixels are not square"],
        unit_not_length_warning: [template: "unit '{unit}' is not a length"],
    ],
]

/** What the host can say about the pixel size of an image or file: explicit metadata only (a length unit and a number), converted to micrometres per pixel through
 *  the unit catalog; anything else is unknown, never a guess (2.1). Every result is [known, value (um/px, the mean of X and Y), x, y (each [value, raw: [scale, unit]]),
 *  warning, source]. Pure functions apart from reading a TIFF header. */
class LCCalibration {
    static Closure logger = { String level, String message, Throwable problem -> }      // set below to lcLog (a class cannot call the script's methods)
    static Map catalog = null                                                            // the catalog in use (catalogFrom), set once the app is known
    static final Set<String> NO_UNIT = ["", "pixel", "pixels", "px", "none", "dimensionless"] as Set   // texts that mean "no unit": unknown, and nothing to warn about
    static final double MICRONS_PER_INCH = 25400.0d      // 1 inch = 25.4 mm: the TIFF ResolutionUnit INCH (a tag value, not a unit name of the catalog)
    static final double MICRONS_PER_CM = 1.0e4d          // the TIFF ResolutionUnit CENTIMETER
    static final String OME_MARKER = "<OME"              // the TIFF description of an OME-TIFF is OME-XML

    /** The catalog the rules use, from the conformance data (`wrong_science.calibration` and `messages`); refuses data that does not have the expected shape. */
    static Map catalogFrom(Map data) {
        def calibration = data?.wrong_science?.calibration
        if (!(calibration?.length_units instanceof Map) || !calibration.length_units) throw new IllegalArgumentException("no wrong_science.calibration.length_units")
        def symbols = [:], words = [:]
        calibration.length_units.each { name, entry ->
            if (!(entry.um_per_unit instanceof Number) || !(entry.um_per_unit > 0) || !(entry.symbols instanceof List) || !(entry.words instanceof List))
                throw new IllegalArgumentException("length unit '" + name + "' has no positive um_per_unit, symbols and words")
            entry.symbols.each { symbols[it as String] = entry.um_per_unit as double }
            entry.words.each { words[it as String] = entry.um_per_unit as double }
        }
        def dpi = calibration.default_resolution_dpi
        def tolerance = calibration.anisotropy_tolerance?.relative_to_larger
        if (!(tolerance instanceof Number) || !(dpi?.values instanceof List) || !(dpi?.per_cm instanceof List) || !(dpi?.tolerance_relative instanceof Number) || !(calibration.damaged_micro_prefix instanceof String))
            throw new IllegalArgumentException("the anisotropy tolerance, the default resolutions or the damaged micro prefix are missing")
        def messages = [:]
        ["calibration_required", "calibration_unknown_tooltip", "unit_damaged_warning", "pixels_not_square_warning", "unit_not_length_warning"].each { key ->
            if (!(data.messages?.get(key)?.template instanceof String)) throw new IllegalArgumentException("no message '" + key + "'")
            messages[key] = data.messages[key].template as String
        }
        return [symbols: symbols, words: words, damaged: calibration.damaged_micro_prefix as String, tolerance: tolerance as double,
                inch: dpi.values.collect { it as double }, centimetre: dpi.per_cm.collect { it as double }, resolutionTolerance: dpi.tolerance_relative as double, messages: messages]
    }

    /** A message of the conformance data with its `{name}` placeholders filled. */
    static String message(String key, Map values = [:]) {
        def text = catalog.messages[key] as String
        values.each { name, value -> text = text.replace("{" + name + "}", value as String) }
        return text
    }

    /** One unit text: [factor (um per unit) or null, warning or null]. Symbols (m, nm, um, mm, cm, the micro signs, the Angstrom signs) are exact text, case-sensitive, nothing trimmed;
     *  words are matched case-insensitively after trimming; U+FFFD followed by m is a damaged micro sign; texts that say "no unit" are unknown quietly; anything else is not a length. */
    static Map unit(String text) {
        if (text == null) return noFactor()
        if (catalog.symbols.containsKey(text)) return [factor: catalog.symbols[text], warning: null]
        def word = text.trim().toLowerCase(Locale.ROOT)
        if (catalog.words.containsKey(word)) return [factor: catalog.words[word], warning: null]
        if (text == catalog.damaged + "m") return [factor: null, warning: message("unit_damaged_warning", [unit: text])]
        if (word in NO_UNIT) return noFactor()
        return [factor: null, warning: message("unit_not_length_warning", [unit: text])]
    }

    /** A unit text that gives no length and nothing to warn about. */
    static Map noFactor() { return [factor: null, warning: null] }

    /** An axis with no value (unknown). */
    static Map noValue() { return [value: null] }

    /** One axis: `scale` in the unit `text`, as [value (um per pixel) or null, raw: [scale, unit], warning]. */
    static Map axis(double scale, String text) {
        def found = unit(text)
        def raw = [scale: scale, unit: text]
        if (found.factor == null || !Double.isFinite(scale) || !(scale > 0.0d)) return [value: null, raw: raw, warning: found.warning]
        return [value: scale * (found.factor as double), raw: raw, warning: null]
    }

    /** Both axes as one answer: the scalar is known only when both are, and they agree within the tolerance (relative to the larger, 2.1.5), where it is their mean. */
    static Map combine(Map x, Map y, String source) {
        def warning = x.warning ?: y.warning
        if (x.value == null || y.value == null) return [known: false, value: null, x: x, y: y, warning: warning, source: source]
        double a = x.value, b = y.value
        if (Math.abs(a - b) > (catalog.tolerance as double) * Math.max(a, b)) return [known: false, value: null, x: x, y: y, warning: message("pixels_not_square_warning"), source: source]
        return [known: true, value: (a + b) / 2.0d, x: x, y: y, warning: null, source: source]
    }

    /** No source, or one that says nothing: the pixel size is unknown. */
    static Map unknown(String source, String warning = null) {
        return [known: false, value: null, x: noValue(), y: noValue(), warning: warning, source: source]
    }

    /** The calibration of an open image: its Calibration (pixelWidth, pixelHeight and the unit of each axis); a bare scale with the default unit is unknown. */
    static Map ofImage(ImagePlus imp) {
        def calibration = imp?.getCalibration()
        if (calibration == null) return unknown("image")
        return combine(axis(calibration.pixelWidth, calibration.getXUnit()), axis(calibration.pixelHeight, calibration.getYUnit()), "image")
    }

    /** The size, description and calibration of a TIFF file from its header, without loading the pixels: [width, height, calibration (as ImageJ would attach it), description,
     *  pixel_width, pixel_height, tag_unit], or null for a file that is not there (a path still being typed) or whose header cannot be read (said in the Log: enter the pixel size by hand). */
    static Map header(File file) {
        if (file == null || !file.isFile()) return null
        try {
            def info = new ij.io.TiffDecoder(file.absoluteFile.parent + File.separator, file.name).getTiffInfo()
            if (!info) return null
            def first = info[0], calibration = new ij.measure.Calibration()
            if (first.pixelWidth > 0) calibration.pixelWidth = first.pixelWidth
            if (first.pixelHeight > 0) calibration.pixelHeight = first.pixelHeight
            if (first.pixelDepth > 0) calibration.pixelDepth = first.pixelDepth
            calibration.setUnit(first.unit ?: "")
            (first.description ?: "").eachLine { String line ->
                def pair = line.split("=", 2)
                if (pair.length == 2 && pair[0] in ["xorigin", "yorigin", "zorigin"] && pair[1].trim() ==~ /[+-]?[0-9]*[.]?[0-9]+([eE][+-]?[0-9]+)?/) calibration."${pair[0][0]}Origin" = Double.parseDouble(pair[1].trim())
            }
            return [width: first.width, height: first.height, calibration: calibration, description: first.description ?: "", pixel_width: first.pixelWidth, pixel_height: first.pixelHeight, tag_unit: first.unit]
        // groovylint-disable-next-line CatchException
        } catch (Exception problem) {      // not a TIFF / unreadable header (TiffDecoder throws IOException or runtime errors on garbage)
            // not "no calibration" but "could not read it": tell the user instead of silently leaving the field alone
            logger("WARNING", "could not read the pixel size from " + file.path + ": " + problem, problem)
            IJ.log("LabConstrictor: could not read the pixel size from " + file.name + " (" + problem + "); enter it by hand")
            return null
        }
    }

    /** The calibration of a TIFF file by its metadata (2.1.6): OME PhysicalSize with its unit, else an ImageJ `unit=` line, else the TIFF resolution tags when their unit is
     *  INCH or CENTIMETER and they do not look like a default (72 or 96 dpi): nothing else is a calibration. */
    static Map ofFile(File file) {
        def header = header(file)
        if (header == null) return unknown("file")
        def description = header.description as String
        if (description.contains(OME_MARKER)) {
            def attribute = { String name -> (description =~ (name + /="([^"]*)"/)).with { it.find() ? it.group(1) : null } }
            def physical = { String letter ->
                def size = attribute("PhysicalSize" + letter), unitText = attribute("PhysicalSize" + letter + "Unit")
                size != null && size.trim() ==~ /[+-]?[0-9]*[.]?[0-9]+([eE][+-]?[0-9]+)?/ && unitText != null ? axis(Double.parseDouble(size.trim()), unitText) : noValue()    // no unit attribute: the number alone is no evidence
            }
            return combine(physical("X") as Map, physical("Y") as Map, "file")
        }
        def squareHeight = header.pixel_height > 0 && header.pixel_height != 1.0d ? header.pixel_height : header.pixel_width    // no YResolution tag: square pixels, as ImageJ reads it
        def imagejUnit = (description =~ /(?m)^unit=(.*?)\r?$/).with { it.find() ? it.group(1) : null }
        if (imagejUnit != null && header.pixel_width > 0) return combine(axis(header.pixel_width, imagejUnit), axis(squareHeight, imagejUnit), "file")
        return ofResolutionTags(header, squareHeight)
    }

    /** TIFF resolution tags alone: a length only with the unit INCH (also when the file has no ResolutionUnit tag: the TIFF default) or CENTIMETER, and never when the resolution looks like a default. */
    static Map ofResolutionTags(Map header, double squareHeight) {
        def tagUnit = header.tag_unit as String
        def perInch = tagUnit == "inch" || (tagUnit == null && header.pixel_width != 1.0d)
        if (!perInch && tagUnit != "cm") return unknown("file")                      // NONE, or no resolution at all
        if (!(header.pixel_width > 0)) return unknown("file")
        def defaults = perInch ? catalog.inch : catalog.centimetre
        def looksDefault = [header.pixel_width, squareHeight].any { double size ->
            defaults.any { double dpi -> Math.abs(1.0d / size - dpi) <= (catalog.resolutionTolerance as double) * dpi }
        }
        if (looksDefault) {
            logger("INFO", "the TIFF resolution of " + header.pixel_width + " per " + (perInch ? "inch" : "centimetre") + " looks like a default: not a calibration", null)
            return unknown("file")
        }
        double factor = perInch ? MICRONS_PER_INCH : MICRONS_PER_CM
        def tagAxis = { double size -> [value: size * factor, raw: [scale: size, unit: perInch ? "inch" : "cm"], warning: null] }
        return combine(tagAxis(header.pixel_width as double) as Map, tagAxis(squareHeight) as Map, "file")
    }
}

/** Module whose callbacks keep a calibration field in step with the image chosen for it (schema: pixel_size_of): the field has one of three states, `unset` (the box shows 0), `auto` (the
 *  calibration of the chosen file or image) or `user` (a value the person entered); the state is set by the events of the dialog, never inferred by comparing values (2.2). */
class LCModule extends DefaultMutableModule {
    Map<String, List<String>> links = [:]     // image parameter -> [pixel-size parameters]
    Map<String, Map> states = [:]             // pixel-size parameter -> [state: unset|auto|user, value, source]
    Map tool = [:]                            // the tool this dialog is for (which image parameters are optional)
    Map<String, Integer> imageIds = [:]       // chooser label -> ImageJ window ID, taken when the form was built: a label names that window, not "the second window of that title now"
    LCModule(MutableModuleInfo info) { super(info) }
    @Override
    void run() {}                              // all work happens after harvesting
    boolean canceled = false                   // SciJava's ModuleRunner returns the module even after Cancel and only calls cancel() on it: this is the one trace of the press
    @Override
    void cancel() { canceled = true }
    volatile boolean back = false              // Back was pressed (set on the event thread before the dialog closes as a Cancel): the caller goes one window back
    volatile boolean closedByPerson = false    // the dialog was closed by Cancel, Esc or its close box (not by OK): read from the dialog itself, so it is a press even when
                                               // SciJava would also have cancelled on its own (an empty required file when no image is open)

    static Closure logger = { String level, String message, Throwable problem -> }   // set below to lcLog (a class cannot call the script's methods)
    // SciJava resolves callbacks by method name, so each linked image parameter gets a fixed slot (max 8 per tool), and so does each pixel-size field (`edited`).
    void syncImage0() { sync(0) }
    void syncFile0() { sync(0) }
    void syncImage1() { sync(1) }
    void syncFile1() { sync(1) }
    void syncImage2() { sync(2) }
    void syncFile2() { sync(2) }
    void syncImage3() { sync(3) }
    void syncFile3() { sync(3) }
    void syncImage4() { sync(4) }
    void syncFile4() { sync(4) }
    void syncImage5() { sync(5) }
    void syncFile5() { sync(5) }
    void syncImage6() { sync(6) }
    void syncFile6() { sync(6) }
    void syncImage7() { sync(7) }
    void syncFile7() { sync(7) }
    void edited0() { edited(0) }
    void edited1() { edited(1) }
    void edited2() { edited(2) }
    void edited3() { edited(3) }
    void edited4() { edited(4) }
    void edited5() { edited(5) }
    void edited6() { edited(6) }
    void edited7() { edited(7) }
    /** The open images as the image choosers list them, in window order: label -> image. A label is the window title; a title that several windows share (CARE pairs:
     *  01.tif from the low and from the high SNR folder) is listed once per window, the second and later as "01.tif (2)", "01.tif (3)"... A chooser cannot select the
     *  second of two equal entries (Swing selects the first equal item), and a title alone cannot say which window was meant. */
    static Map<String, ImagePlus> openImageChoices() {
        def images = ((WindowManager.getIDList() ?: new int[0]) as List).collect { WindowManager.getImage(it as int) }.findAll { it != null }
        def titles = images*.getTitle() as Set
        Map<String, ImagePlus> choices = [:]
        images.each { ImagePlus imp ->
            String label = imp.getTitle()
            for (int n = 2; choices.containsKey(label) || (label != imp.getTitle() && label in titles); n++) label = imp.getTitle() + " (" + n + ")"
            choices[label] = imp
        }
        return choices
    }
    /** The image a chooser names: a label of `openImageChoices` or a window title (dialog, macro replay), or the image itself (macro replay). */
    static ImagePlus imageOf(def value) {
        if (value instanceof ImagePlus) return value
        if (!value) return null
        return openImageChoices()[value as String] ?: WindowManager.getImage(value as String)
    }
    /** The image a chooser of this form names: the window the label meant when the form was built (null when that window was closed since), else as `imageOf`. */
    ImagePlus chosenImage(def value) {
        if (value instanceof String && imageIds.containsKey(value)) return WindowManager.getImage(imageIds[value] as int)
        return imageOf(value)
    }
    /** What image parameter `imageName` exports, the file before the open image (2.2): [kind: "file", file], [kind: "image", image] or null (an optional image that is not used, or no image). */
    static Map sourceOf(Map tool, def module, String imageName) {
        def file = module.getInput(imageName + "_file") as File
        if (file) return [kind: "file", file: file]
        def parameter = (tool.inputs ?: []).find { it.name == imageName }
        if (parameter != null && !parameter.required && !module.getInput("use_" + imageName)) return null
        def image = module instanceof LCModule ? (module as LCModule).chosenImage(module.getInput(imageName)) : imageOf(module.getInput(imageName))
        return image == null ? null : [kind: "image", image: image]
    }
    /** The calibration of what `source` names (unknown when there is none). */
    static Map calibrationOf(Map source) {
        return source == null ? LCCalibration.unknown("image") : source.kind == "file" ? LCCalibration.ofFile(source.file as File) : LCCalibration.ofImage(source.image as ImagePlus)
    }
    /** Callback body: the file or image chosen for image parameter number `slot` changed. */
    private void sync(int slot) { follow(links.keySet().toList()[slot], links.values().flatten() as List<String>) }
    /** Callback body: the pixel-size field number `slot` was changed by the person: a value above 0 is theirs (`user`); 0, the lowest the box can show, clears it and it follows the image again. */
    private void edited(int slot) {
        def name = links.values().flatten().toList()[slot] as String
        def value = getInput(name) as Double
        if (value != null && value > 0.0d) {
            states[name] = [state: "user", value: value, source: "user"]
            return
        }
        states[name] = unset()
        follow(links.find { it.value.contains(name) }.key, [name])
    }
    /** Put the calibration of the source of `imageName` into the given linked fields: known, the field shows it (`auto`); unknown, the field is cleared (`unset`) and the Log says why.
     *  A field the person entered a value in is left alone. */
    private void follow(String imageName, List names) {
        def source = sourceOf(tool, this, imageName)
        def found = calibrationOf(source)
        if (found.warning) say(imageName + ": " + found.warning)
        links[imageName].findAll { it in names }.each { String name ->
            def state = states[name]
            if (state?.state == "user") {
                say("'" + name + "' keeps the value you entered (" + state.value + " um); it overrides the calibration of '" + imageName + "'")
            } else if (found.known) {
                setInput(name, found.value as double)
                states[name] = [state: "auto", value: found.value, source: source.kind]
            } else {
                setInput(name, 0.0d)
                states[name] = unset()
                say(LCCalibration.message("calibration_unknown_tooltip", [of: imageName]))
            }
        }
    }
    static Map unset() { return [state: "unset"] }
    private static void say(String sentence) {
        logger("INFO", sentence, null)
        IJ.log("LabConstrictor: " + sentence)
    }
}

// ---- logging and hooks (the hooks are no-ops unless a test harness is supplied)
hooks = [
    interactive  : true,          // false: never block on modal dialogs (a test harness reads the summary instead); a run from a macro never shows one either (quietRun)
    overrides    : [:],           // parameter name -> value used as dialog default
    preferred    : { String kind -> null },   // "app" / "tool" -> the entry a chooser starts on (null: the one picked last, else the first)
    setup        : { },                       // called once when a run starts
    beforeDialog : { String title -> },       // called just before each dialog is shown
    beforeMessage: { Map summary -> },        // called just before the message that ends a run (a message result, an error, "nothing found"), after its run record is complete
    cancelAfterMs: { null },                  // ms after the start at which Cancel is sent on its own (null: never)
    cancelWindow : { true },                  // false: no small Cancel window while a tool runs (a test harness that does not look for it)
    maxShapes     : { null },                 // a smaller outline cap (null: MAX_SHAPES), so that a test needs no 50 000 outlines
    maxExportBytes: { null },                 // a smaller export limit (null: MAX_EXPORT_BYTES), so that a test needs no huge image
    pruneCommand : { List<String> command -> command },   // the command started after a run to prune (a test puts a recorder, or a failing command, in its place)
    lookupTimeoutMs: { null },                // a shorter time limit for a ChoicesFrom lookup (null: LOOKUP_TIMEOUT_MS), so that a test needs no 60 s
    whileWaiting : { long elapsedMs -> },     // called at every look at a run or a lookup in flight (a test ends Fiji from here: no worker may outlive it)
    cancelWhen   : { long elapsedMs -> false },   // true: Cancel is sent now (a test presses it when its tool is certainly inside its blocking call; no time can say that)
    awaitPrune   : { false },                 // true: the run waits for the prune it started (a test reads the folders afterwards); never in normal use
    finish       : { Map summary -> },        // called with the run's summary on every way out; its value is the script's result
]

def harnessPath = System.getenv("LC_FIJI_HARNESS")

if (harnessPath) hooks += new GroovyShell(this.class.classLoader).evaluate(new File(harnessPath)) as Map

// A run started from a macro (or with no screen) opens no modal dialog: nobody may be there to close it, and the macro would wait on it forever. What a dialog would
// say goes to the Log and the status bar instead. Set by labConstrictorRun from the macro options first: the script runs on a thread of the ScriptService, where
// IJ.isMacro() does not always know that a macro started it.
quietRun = false

/** Whether a modal dialog may be opened now: a person runs the plugin from the menu, and no test harness stands in for them. */
boolean mayShowDialog() { return hooks.interactive && !quietRun }

/** Tell the person what a dialog titled `title` would say: from the menu, that dialog (IJ.error when `error`, else IJ.showMessage); from a macro or with no screen,
 *  the Log (unless the text is `logged` already) and the status bar, so that nothing waits for a click. With a test harness and no macro, nothing: it reads the summary. */
void tellPerson(String title, String text, boolean error, boolean logged = false) {
    if (mayShowDialog()) {
        if (error) IJ.error(title, text) else IJ.showMessage(title, text)
        return
    }
    if (!quietRun) return
    if (!logged) IJ.log(title + ": " + text)
    IJ.showStatus(title + ": " + (text.readLines().find { it.trim() } ?: "").trim())
}

/** The LabConstrictor home folder: $LC_HOME, else ~/.labconstrictor (registry, state, runs and the log live under it). */
String lcHome() { System.getenv("LC_HOME") ?: (System.getProperty("user.home") + "/.labconstrictor") }

/** This plugin's version as an app's host_requirements is compared with (Tools #155): the jar manifest's Implementation-Version, which the release workflow sets from the tag;
 *  null (unknown) for the loose script, which has no jar. The system property lc.fiji.plugin_version replaces it (tests, read at each use). */
String pluginVersion() {
    String forced = System.getProperty("lc.fiji.plugin_version")
    if (forced != null) return forced ?: null
    try {
        return Thread.currentThread().contextClassLoader.loadClass("org.cellmigrationlab.labconstrictor.LabConstrictorCommand").getPackage()?.getImplementationVersion()
    } catch (ClassNotFoundException ignored) {
        return null
    }
}

LCModule.logger = { String level, String message, Throwable problem -> lcLog(level, message, problem) }
LCCalibration.logger = LCModule.logger
LCCalibration.catalog = LCCalibration.catalogFrom(UNIT_CATALOG_FALLBACK)

@Field boolean logRotationFailureShown = false     // a rotation that fails is reported once per session (stderr: the log is what failed)

/** Rotate the log: .log.4 becomes .log.5 (the oldest copy is dropped), ... the log becomes .log.1. Each step replaces what is there
 *  (File.renameTo does not on Windows). A step that fails (Windows: the file is open in another program) leaves the log to grow and is reported once. */
void rotateLog(File file) {
    try {
        for (int n = LOG_BACKUPS; n >= 1; n--) {
            def from = n == 1 ? file : new File(file.parentFile, file.name + "." + (n - 1))
            if (from.exists()) Files.move(from.toPath(), new File(file.parentFile, file.name + "." + n).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (IOException problem) {
        if (!logRotationFailureShown) {
            logRotationFailureShown = true
            // groovylint-disable-next-line SystemErrPrint
            System.err.println("LabConstrictor: could not rotate the log file " + file + " (it keeps growing): " + problem)
        }
    }
}

/** Append one entry to the log shared with the Python tools (<LC_HOME>/logs/labconstrictor.log, rotated at 1 MB, five copies kept). Never throws. */
void lcLog(String level, String message, Throwable problem = null) {
    try {
        def file = new File(lcHome(), "logs/labconstrictor.log")
        file.parentFile.mkdirs()
        if (file.length() > LOG_MAX_BYTES) rotateLog(file)
        def stamp = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date())
        def text = stamp + " " + level.padRight(7) + " pid=" + ProcessHandle.current().pid() + " fiji: " + message.replace("\r", "") + "\n"
        if (problem) { def w = new StringWriter(); problem.printStackTrace(new PrintWriter(w)); text += w.toString() }
        file.append(text, "UTF-8")
    // groovylint-disable-next-line CatchException
    } catch (Exception failure) {
        // the log itself is broken (disk full, read-only home): there is nowhere else to write, so say it once on stderr and carry on
        // groovylint-disable-next-line SystemErrPrint
        System.err.println("LabConstrictor: could not write the log file: " + failure)
    }
}

@Field GroovyClassLoader libLoader = null                    // compiles the helper sources; one loader, so that a helper can use another
@Field final Map<String, Class> libraries = [:]              // helper name -> its class (compiled on first use)
@Field final Map<String, List<String>> LIB_USES = [LCRunRecord: ["LCRetention"]]   // a helper that names another helper's class needs it compiled first (same loader)

/** The source text of the helper `name`: from $LC_FIJI_LIB when that is set, else from the jar, else from the `lib` folder next to the loose script. A helper that
 *  is nowhere is an error that says where it looked: the plugin never runs without a part of itself. */
String libSource(String name) {
    String file = name + ".groovy", looked = ""
    String folder = System.getenv(LIB_ENV)
    if (folder) {
        looked = new File(folder, file).path
        if (new File(folder, file).isFile()) return new File(folder, file).getText("UTF-8")
    } else {
        InputStream stream = this.class.classLoader.getResourceAsStream(LIB_PACKAGE + file)
        if (stream != null) return stream.withCloseable { InputStream s -> s.getText("UTF-8") }
        looked = "the jar (" + LIB_PACKAGE + file + ")"
        String scriptPath = binding.hasVariable("javax.script.filename") ? binding.getVariable("javax.script.filename") as String : null
        File beside = scriptPath ? new File(new File(scriptPath).absoluteFile.parentFile, LIB_FOLDER + File.separator + file) : null
        if (beside?.isFile()) return beside.getText("UTF-8")
        if (beside != null) looked += " and " + beside.path
    }
    throw new IllegalStateException("LabConstrictor could not find its helper file " + file + " (looked in " + looked + "). Install the plugin jar, or copy the lib folder next to the script.")
}

/** The class of the helper `name` (a file of src/main/resources/.../lib): compiled once. Its methods are called on the class, e.g. `lib("LCRetention").writeDone(folder, "ok")`. */
Class lib(String name) {
    if (!libraries.containsKey(name)) {
        (LIB_USES[name] ?: []).each { String used -> lib(used) }
        if (libLoader == null) libLoader = new GroovyClassLoader(this.class.classLoader)
        libraries[name] = libLoader.parseClass(libSource(name), name + ".groovy")
    }
    return libraries[name]
}

/** Delete a temporary folder of the host's own (a job folder outside <home>); a folder that cannot be removed is logged once (it stays on disk), never ignored.
 *  Nothing under <home>/results or <home>/runs is ever deleted by the host (3.1): such a folder is refused here, in one place. */
void removeFolder(File folder, String what) {
    try {
        if (lib("LCRetention").touchesRetentionRoots(new File(lcHome()), folder)) {
            lcLog("ERROR", "refusing to remove the " + what + " " + folder + ": hosts never delete anything under results/ or runs/ (only the Tools prune does)")
            return
        }
        if (folder.exists() && !folder.deleteDir()) lcLog("WARNING", "could not remove the " + what + " " + folder)
    } catch (SecurityException problem) {
        lcLog("WARNING", "could not remove the " + what + " " + folder + ": " + problem, problem)
    }
}

/** The unit catalog the calibration rules use: the conformance data of the app's own Tools (`python -m labconstrictor_tools.conformance --path`, run with the app's interpreter,
 *  so that every later edit of the shared file is followed), or the copy built into this script when that Tools has no conformance module (an older app) or its data is not
 *  usable: the Log says which. Returns "app" or "built-in". */
String useUnitCatalog(Map app) {
    try {
        def builder = new ProcessBuilder([app.python as String, "-m", "labconstrictor_tools.conformance", "--path"])
        builder.environment().putAll([PYTHONPATH: app.runtime_path as String, PYTHONNOUSERSITE: "1", PYTHONSAFEPATH: "1", PYTHONIOENCODING: "utf-8"])
        SCRUBBED_ENV.each { builder.environment().remove(it) }
        builder.directory(new File(System.getProperty("user.dir")))
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        def process = builder.start()
        def output = new StringBuffer()
        def reader = Thread.start { output << process.inputStream.getText("UTF-8") }
        if (!process.waitFor(CATALOG_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("no answer within " + CATALOG_TIMEOUT_S + " s") }
        reader.join((CATALOG_TIMEOUT_S * MS_PER_SECOND) as long)
        if (process.exitValue() != 0) throw new IOException("exit code " + process.exitValue())
        def file = new File(output.toString().readLines().findAll { it.trim() }.last().trim())
        if (!file.isFile() || file.name != "conformance.json") throw new IOException("not the conformance file: " + file)
        LCCalibration.catalog = LCCalibration.catalogFrom(new JsonSlurper().parseText(file.getText("UTF-8")) as Map)
        lcLog("INFO", "calibration: unit catalog of " + app.name + " (" + file.path + ")")
        return "app"
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {          // an app whose Tools predates the conformance data, or data that cannot be used: the built-in copy is the fallback, said once
        LCCalibration.catalog = LCCalibration.catalogFrom(UNIT_CATALOG_FALLBACK)
        lcLog("WARNING", "calibration: " + app.name + " has no usable unit catalog (" + problem + "): using the one built into this plugin", problem)
        IJ.log("LabConstrictor: the Tools of " + app.name + " have no unit catalog (" + problem.message + "); using the catalog built into this plugin")
        return "built-in"
    }
}

// ---- registry and trust checks (same rules as labconstrictor_tools.registry)
/** Directories searched, highest priority first: per-user, LC_APPS_PATH, system-wide. */
List<File> registryDirs() {
    def dirs = [new File(lcHome(), "apps")]
    (System.getenv("LC_APPS_PATH") ?: "").split(File.pathSeparator).findAll { it }.each { dirs << new File(it) }
    def os = System.getProperty("os.name").toLowerCase()
    dirs << (os.contains("win") ? new File((System.getenv("PROGRAMDATA") ?: "C:\\ProgramData") + "\\LabConstrictor\\apps")
             : os.contains("mac") ? new File("/Library/Application Support/LabConstrictor/apps") : new File("/etc/labconstrictor/apps"))
    return dirs
}

/** Identifiers that become file names (app, tool and parameter names): the same plain-name rule as the Python registry. */
boolean plainName(def text) {
    return text instanceof String && text && text != "." && text != ".." && !text.any { it in ["/", "\\", "\0"] as Set } && text == text.trim()
}

/** A SciJava item name / Python identifier: parameter names must pass this before they become dialog items. */
boolean identifier(def text) { return text instanceof String && (text ==~ /[A-Za-z_][A-Za-z0-9_]*/) }

/** A tool id from the schema (it becomes part of the `lc:<id>` task name and of file names). */
boolean toolId(def text) { return text instanceof String && (text ==~ /[A-Za-z0-9_][A-Za-z0-9_.-]*/) }   // @tool(id=...) may contain - and .

/** `text` made safe for a file name: runs of other characters become "_", no leading dots. */
String slug(String text) { return text.replaceAll(/[^A-Za-z0-9_.-]+/, "_").replaceFirst(/^\.+/, "") ?: "x" }

/** False on Windows, where the owner / mode checks of the trust rules cannot be made. */
boolean isPosixHost() { return !System.getProperty("os.name").toLowerCase().contains("win") }

/** unix permission bits of `path`, or null where the file system has no such notion (then the POSIX checks cannot apply). */
Integer unixMode(java.nio.file.Path path) {
    try { return java.nio.file.Files.getAttribute(path, "unix:mode") as Integer }
    catch (UnsupportedOperationException | IllegalArgumentException problem) {
        lcLog("WARNING", "no unix permission bits for " + path + " (" + problem + "): the permission checks do not apply to it")
        return null
    }
}

/** Writable by everybody (a directory with the sticky bit, like /tmp, only lets owners replace their own files). */
boolean worldWritable(File file, boolean directory) {
    def path = file.toPath()
    def mode = unixMode(path)
    if (mode == null)
        return java.nio.file.Files.getPosixFilePermissions(path).contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)
    return (mode & MODE_OTHERS_WRITE) != 0 && !(directory && (mode & MODE_STICKY) != 0)
}

/** Ownership and permission policy for a file hosts read to decide what to start (same as registry._file_reason). */
String fileReason(File file, boolean userDir, String what) {
    def path = file.toPath()
    def owner = java.nio.file.Files.getOwner(path).name
    // per-user entries must be ours; entries in shared folders (LC_APPS_PATH, /etc) may also belong to root (the administrator)
    if (owner != System.getProperty("user.name") && !(owner == "root" && !userDir))
        return what + " is not owned by the current user" + (userDir ? "" : " or root")
    def permissions = java.nio.file.Files.getPosixFilePermissions(path)
    if (permissions.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE) || permissions.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE))
        return what + " is writable by other users"
    return null
}

/** Why an entry must not be used to start a process, or null. Fails closed: a check that cannot be made is a reason. */
String untrustedReason(File entryFile, Map entry, boolean userDir) {
    try {
        // lexical containment (symlinks inside the prefix are normal: a venv's python links to the base interpreter)
        def python = new File(entry.python).absoluteFile.toPath().normalize(), prefix = new File(entry.prefix).absoluteFile.toPath().normalize()
        if (!python.startsWith(prefix))
            return "interpreter " + entry.python + " is not inside the install prefix " + entry.prefix
        if (prefix.parent == null)
            return "the install prefix " + prefix + " is a filesystem root"
        if (!isPosixHost()) return null                                  // Windows: no POSIX ownership/mode to check (known, not an error)
        try { java.nio.file.Files.getPosixFilePermissions(entryFile.toPath()) }
        catch (UnsupportedOperationException problem) {                  // a file system without POSIX permissions (known): the entry cannot be checked
            lcLog("WARNING", "the registry entry " + entryFile + " is not checked for permissions: its file system has no POSIX permissions (" + problem + ")")
            return null
        }
        def reason = fileReason(entryFile, userDir, "entry file")
        if (reason) return reason
        def schemaFile = new File(entry.schema_path).absoluteFile
        if (schemaFile.parentFile.toPath().normalize() != entryFile.absoluteFile.parentFile.toPath().normalize())
            return "schema file " + entry.schema_path + " is not in the same folder as the entry"
        if (schemaFile.exists()) {                                       // a missing schema is reported later, with its own message
            reason = fileReason(schemaFile, userDir, "schema file")
            if (reason) return reason
        }
        // anybody who can replace the interpreter (or its folders) can run code as this user the next time an app is started
        for (item in [[python.toFile(), false, "interpreter"], [python.parent.toFile(), true, "interpreter folder"], [prefix.toFile(), true, "install prefix"]]) {
            if (item[0].exists() && worldWritable(item[0] as File, item[1] as boolean))
                return item[2] + " " + item[0] + " is writable by everybody"
        }
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {
        lcLog("WARNING", "cannot verify the registry entry " + entryFile + ": " + problem, problem)
        return "cannot verify the registry entry permissions (" + problem + ")"
    }
    return null
}

@Field final List<String> PARAMETER_TYPES = ["string", "integer", "float", "boolean", "choice", "image", "labels", "table", "file", "folder"]

/** The registry entry is untrusted JSON: check its shape before any field is used (same rules as registry._validated_entry). */
String entryProblem(def entry) {
    if (!(entry instanceof Map)) return "the entry is not a JSON object"
    for (key in ["name", "python", "prefix", "module", "schema_path"])
        if (!(entry[key] instanceof String) || !entry[key]) return "field '" + key + "' must be a non-empty string"
    if (!plainName(entry.name)) return "invalid app name '" + entry.name + "': it must be a plain name without path separators"
    if (entry.pythonpath != null && !(entry.pythonpath instanceof List && entry.pythonpath.every { it instanceof String }))
        return "field 'pythonpath' must be a list of strings"
    if (entry.runtime_path != null && !(entry.runtime_path instanceof String)) return "field 'runtime_path' must be a string"
    return null
}

/** The cached schema is untrusted JSON too: shape, plus the names that later become file names or SciJava item names. */
String schemaProblem(def schema) {
    if (!(schema instanceof Map)) return "schema is not a JSON object"
    if (!(schema.protocol in SUPPORTED_PROTOCOLS)) return "schema protocol " + schema.protocol + " is not supported"
    if (!(schema.tools instanceof List)) return "schema has no list of tools"
    for (tool in schema.tools) {
        if (!(tool instanceof Map) || !(tool.label instanceof String) || !toolId(tool.id) || !(tool.inputs instanceof List) || !(tool.outputs instanceof List))
            return "a tool has an unexpected structure (needs a plain id, a text label, inputs and outputs lists)"
        for (p in tool.inputs) {
            if (!(p instanceof Map) || !identifier(p.name) || !(p.label instanceof String))
                return "tool '" + tool.id + "' has a parameter without an identifier name and a text label"
            if (p.type == "choice" && !(p.choices instanceof List && p.choices)) return "tool '" + tool.id + "': choice parameter '" + p.name + "' has no choices"
        }
    }
    return null
}

/** The tools of a checked schema that the dialog can show, and the sentences for those it cannot: a tool with a parameter of a type this host does not know
 *  is left out (the other tools of the app stay usable), like the Napari form. */
Map usableTools(Map schema) {
    def tools = [], skipped = []
    schema.tools.each { tool ->
        def unknown = tool.inputs.find { !(it.type in PARAMETER_TYPES) }
        if (unknown) skipped << ("tool '" + tool.id + "': this tool cannot be shown: parameter '" + unknown.name + "' has the unknown type '" + unknown.type + "'")
        else tools << tool
    }
    return [tools: tools, skipped: skipped]
}

/** Read every registry directory and return [home, apps (name -> entry + schema), problems]: one broken or untrusted app never hides the others. */
Map discoverApps() {
    def slurper = new JsonSlurper()
    def apps = [:], problems = [], skip = [] as Set
    registryDirs().eachWithIndex { File dir, int index ->
        def files = dir.listFiles({ File f -> f.name.endsWith(".json") && !f.name.endsWith(".schema.json") } as FileFilter)
        (files ?: [] as File[]).sort().each { File file ->
            def name = file.name.replaceAll(/\.json$/, "")
            if (apps.containsKey(name) || skip.contains(name)) return          // a higher-priority directory already provided it
            try {                                                            // one broken app must not hide the others
                def entry = slurper.parseText(file.text)
                def malformed = entryProblem(entry)
                if (malformed) { problems << (file.name + ": " + malformed); skip << name; return }
                name = entry.name
                if (apps.containsKey(name) || skip.contains(name)) return          // the file name differs from the app name it claims: priority stays with the earlier directory
                def hosting = lib("LCHosts").listedInFiji(entry as Map)                       // docs/PROTOCOL.md "App hosts": does the app declare that Fiji may list it?
                if (!hosting.listed) { problems << hosting.sentence; skip << name; return }       // left out like the other skipped apps: Fiji Log and Tools log, the exact sentence
                if (hosting.sentence) { lcLog("WARNING", hosting.sentence); IJ.log("LabConstrictor: " + hosting.sentence) }   // no declaration: listed, and said every time
                if (!new File(entry.python).exists()) { problems << (name + ": not available on this machine (interpreter " + entry.python + " is missing)"); skip << name; return }
                def reason = untrustedReason(file, entry, index == 0)
                if (reason) { problems << (name + ": ignored: " + reason); skip << name; return }
                def schema = slurper.parseText(new File(entry.schema_path).text)
                def badSchema = schemaProblem(schema)
                if (badSchema) throw new IllegalStateException(badSchema)
                def compat = lib("LCCompat").checkForHost(schema as Map, SUPPORTED_PROTOCOLS)         // docs/PROTOCOL.md: may this host use what this Tools wrote?
                if (compat.status == "refuse") { problems << (name + ": ignored: " + compat.reason); skip << name; return }
                if (compat.status == "warn") { lcLog("WARNING", name + ": " + compat.reason); IJ.log("LabConstrictor: " + name + ": " + compat.reason) }
                def needs = lib("LCHostRequirements").checkInFiji(entry as Map, pluginVersion())   // docs/PROTOCOL.md "Host requirements": is this plugin new enough for the app?
                if (needs.status == "refuse") { problems << needs.sentence; skip << name; return }   // required: true and too old: left out, the exact sentence says which plugin to get
                if (needs.status == "warn") { lcLog("WARNING", needs.sentence); IJ.log("LabConstrictor: " + needs.sentence) }      // listed, and said in the Log window every time
                def usable = usableTools(schema)
                usable.skipped.each { problems << (name + ": " + it) }
                if (!usable.tools) throw new IllegalStateException("no tool of the app can be shown")
                schema = schema + [tools: usable.tools]
                apps[name] = entry + [pythonpath: entry.pythonpath ?: [], runtime_path: entry.runtime_path ?: "", schema: schema]
            } catch (IllegalStateException e) {                    // an invalid schema: expected, reported below with the other problems
                problems << (file.name + ": " + e.message)
            // groovylint-disable-next-line CatchException
            } catch (Exception e) {                                // broad on purpose: one broken entry must not hide the other apps; reported below, the stack goes to the log
                lcLog("WARNING", "app entry " + file.name + " could not be loaded: " + e, e)
                problems << (file.name + ": " + e.message)
            }
        }
    }
    if (problems) { IJ.log("LabConstrictor: skipped " + problems.join("; ")); problems.each { lcLog("WARNING", "app skipped: " + it) } }
    return [home: lcHome(), apps: apps, problems: problems]
}

/** No registered app can be used: say why (dialog and log) and finish. */
def reportNoApps(Map found, Map summary) {
    def why = found.problems ? "\n\nSkipped:\n" + found.problems.join("\n") : ""
    lcLog("ERROR", "no usable apps in " + found.home + "/apps" + why.replace("\n", " | "))
    tellPerson("LabConstrictor", "No LabConstrictor apps are registered in " + found.home + "/apps." + why +
                                 "\n\nCheck with: labconstrictor-tools doctor   (log: " + new File(lcHome(), "logs/labconstrictor.log").path + ")", true)
    return hooks.finish(summary + [error: "no apps registered"])
}

// ---- the dialog
/** An empty module description (title = label = name) that the dialog items are added to. It is marked `no-record`: Fiji's macro recorder (imagej-legacy) would
 *  otherwise write each dialog as its own line, run("<dialog title>", ...) (the app chooser as run("LabConstrictor", "choice=...")), which a macro cannot replay.
 *  The one line a run leaves is that of the menu command, run("LabConstrictor Tools...", "app=... tool=..."), with the options recordRun gives it. */
MutableModuleInfo newInfo(String title) {
    def info = new DefaultMutableModuleInfo()
    info.setModuleClass(LCModule)
    info.setLabel(title)
    info.setName(title)
    info.set("no-record", "true")
    return info
}

/** Add one dialog item to `info`; `o` carries label, description, required, default, min, max, step, choices, callback or message (a read-only note). */
def addItem(MutableModuleInfo info, String name, Class type, Map o) {
    def item = new DefaultMutableModuleItem(info, name, type)
    item.setLabel(o.label ?: name)
    if (o.description) item.setDescription(o.description)
    item.setRequired(o.required != false)
    item.setPersisted(false)                    // never remember values between runs: a stale '(or file)' would silently beat the open image
    if (o.default != null) item.setDefaultValue(o.default)
    if (o.min != null) item.setMinimumValue(o.min)
    if (o.max != null) item.setMaximumValue(o.max)
    if (o.step != null) item.setStepSize(o.step)
    if (o.choices) item.setChoices(o.choices)
    if (o.callback) item.setCallback(o.callback)
    if (o.message) item.setVisibility(org.scijava.ItemVisibility.MESSAGE)
    info.addInput(item)
    return item
}

/** Show Fiji's native input dialog for `info`; returns the harvested module, or null if cancelled. `o`: the tool's `links`, `tool` and `states` (a tool form), and `back`:
 *  the dialog has a Back button beside OK and Cancel; after Back the module comes back with `back` set (it is cancelled too: the caller goes one window back). */
def harvest(MutableModuleInfo info, String title, Map o = [:]) {
    hooks.beforeDialog(title)
    def module = new LCModule(info)
    module.links = (o.links ?: [:]) as Map
    module.tool = (o.tool ?: [:]) as Map
    module.states.putAll((o.states ?: [:]) as Map)     // what the fields start as: set by the dialog's own events from here on (2.2)
    module.imageIds.putAll((o.imageIds ?: [:]) as Map)
    def tool = module.tool
    def watch = watchDialog(title, module, o.back as boolean)
    def harvested
    try {
        harvested = moduleService.run(module, true).get()
    } finally {
        if (watch) java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(watch.listener as java.awt.event.AWTEventListener)
    }
    if (o.back && !watch.seen[0] && !IJ.isMacro()) lcLog("INFO", "no dialog '" + title + "' was seen, so it got no Back button (SciJava may have asked another way)")
    if (module.back) return module
    // Cancel: the module still comes back (ModuleRunner.call), so it is asked, not only null-checked. SciJava also cancels before any dialog when a required image has no open window
    // to take: that is no press, the run goes on and the tool refuses with a named reason (missing_parameter), as it always did. Any other Cancel (an empty required file included) is a press,
    // and so is a Cancel the person pressed on the dialog (`closedByPerson`), whatever SciJava would have done after OK.
    boolean noImageToTake = (tool.inputs ?: []).any { it.required != false && it.type in ["image", "labels"] } && !WindowManager.getImageTitles()
    boolean pressed = harvested.canceled && (module.closedByPerson || !noImageToTake)
    return pressed ? null : harvested
}

// ---- Back: one window back (the form -> the tool chooser -> the app chooser)
/** Which window Back goes to from `step` ("form", "tool" or "app"), with `apps` apps and `tools` tools in the app picked: "tool", "app", or null when there is no window
 *  before (a chooser with one entry is never shown, so Back skips it). */
String windowBefore(String step, int apps, int tools) {
    if (step == "form" && tools > 1) return "tool"
    return step in ["form", "tool"] && apps > 1 ? "app" : null
}

/** The first component named `name` in `root` (itself included), or null. */
java.awt.Component namedIn(java.awt.Component root, String name) {
    if (root.getName() == name) return root
    if (!(root instanceof java.awt.Container)) return null
    return (root as java.awt.Container).getComponents().findResult { namedIn(it, name) }
}

/** Put a Back button first in the row of OK and Cancel of `pane`: pressing it calls `onBack`, then closes the dialog as Cancel does (SciJava's dialogs have no third button).
 *  False when the pane has no such row (a look that builds its buttons another way). */
boolean addBackButton(javax.swing.JOptionPane pane, Closure onBack) {
    def row = namedIn(pane, BUTTON_ROW) as java.awt.Container
    if (row == null) return false
    def button = new javax.swing.JButton(BACK_TEXT)
    button.setToolTipText("Go back to the window before")
    button.addActionListener { onBack(); pane.setValue(javax.swing.JOptionPane.CANCEL_OPTION) }
    row.add(button, 0)
    return true
}

/** While the dialog `title` opens: note how the person closes it (`module.closedByPerson`: Cancel, Esc or the close box, not OK) and, with `offerBack`, give it a Back button
 *  that sets `module.back`. Returns [listener, seen] for harvest to remove the listener and to know the dialog was there. Both are attached on the event thread as the dialog
 *  opens, before anything can be pressed; the dialog widens if the row needs more room. */
Map watchDialog(String title, LCModule module, boolean offerBack) {
    boolean[] seen = [false]
    def listener = { java.awt.AWTEvent event ->
        def window = event.getSource()
        if (event.getID() != java.awt.event.WindowEvent.WINDOW_OPENED || !(window instanceof javax.swing.JDialog) || window.getTitle() != title || seen[0]) return
        seen[0] = true
        def pane = findOptionPane(window)
        pane?.addPropertyChangeListener(javax.swing.JOptionPane.VALUE_PROPERTY, { java.beans.PropertyChangeEvent change ->
            def value = change.getNewValue()
            if (value != javax.swing.JOptionPane.UNINITIALIZED_VALUE && value != javax.swing.JOptionPane.OK_OPTION) module.closedByPerson = true
        } as java.beans.PropertyChangeListener)
        if (!offerBack) return
        if (pane && addBackButton(pane, { module.back = true })) {
            window.validate()
            def row = namedIn(pane, BUTTON_ROW)
            int missing = row.getPreferredSize().width - row.getWidth()
            if (missing > 0) window.setSize(window.getWidth() + missing, window.getHeight())
            window.validate()
            return
        }
        lcLog("WARNING", "the dialog '" + title + "' has no row of OK and Cancel to put Back into (look and feel: " + javax.swing.UIManager.getLookAndFeel()?.getName() + ")")
        IJ.log("LabConstrictor: this window has no Back button; press Cancel and start again from the menu to go back")
    } as java.awt.event.AWTEventListener
    java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(listener, java.awt.AWTEvent.WINDOW_EVENT_MASK)
    return [listener: listener, seen: seen]
}

/** The option pane inside `root` (SciJava's dialog is one), or null. */
javax.swing.JOptionPane findOptionPane(java.awt.Component root) {
    if (root instanceof javax.swing.JOptionPane) return root as javax.swing.JOptionPane
    if (!(root instanceof java.awt.Container)) return null
    return (root as java.awt.Container).getComponents().findResult { findOptionPane(it) } as javax.swing.JOptionPane
}

/** [name shown in the chooser, tool] for each tool of the app: the label, or `label (id)` when two tools share a label (never pick the wrong one). */
List toolChoices(Map app) {
    def labels = app.schema.tools.collect { it.label }
    return app.schema.tools.collect { t -> [labels.count(t.label) == 1 ? t.label : t.label + " (" + t.id + ")", t] }
}

/** Ask the user to pick one of `choices`; a single choice needs no dialog (and avoids SciJava's single-input prompt). Returns the entry, null after Cancel, or
 *  BACK after Back (offered with `offerBack`). */
def pickOne(String title, String label, List<String> choices, String preferred, boolean offerBack = false) {
    if (choices.size() == 1) return choices[0]
    def info = newInfo(title)
    addItem(info, "choice", String, [label: label, choices: choices, default: choices.find { it.equalsIgnoreCase(preferred ?: "") } ?: choices[0]])
    def module = harvest(info, title, [back: offerBack])
    return module?.back ? BACK : module?.getInput("choice")
}

/** Inputs in the order the dialog shows them: the parameters of a `group` together (where the group first appears), `advanced` ones
 *  after all the others. Without group/advanced hints the order is unchanged. (Same rule as the Napari form.) */
List presentationOrder(List inputs) {
    if (!inputs.any { it.group || it.advanced }) return inputs
    def first = [:]                                                   // [advanced?, group] -> index where the group first appears
    inputs.eachWithIndex { p, i -> if (p.group) first.putIfAbsent([p.advanced ? 1 : 0, p.group], i) }
    def keyOf = { p, i -> [p.advanced ? 1 : 0, p.group ? first[[p.advanced ? 1 : 0, p.group]] : i, i] }
    def keyed = inputs.withIndex().collect { p, i -> [p, keyOf(p, i)] }
    return keyed.sort(false) { a, b -> a[1][0] <=> b[1][0] ?: a[1][1] <=> b[1][1] ?: a[1][2] <=> b[1][2] }.collect { it[0] }
}

/** The "channel" field of an image parameter declared with PickChannel: a number from 1 (the channels of the chosen image or file are checked when the run starts). */
void addChannelItem(MutableModuleInfo info, Map p, String defaultImageTitle, Map overrides) {
    def imp = defaultImageTitle ? LCModule.imageOf(defaultImageTitle) : null
    def start = overrides.containsKey(p.name + "_channel") ? overrides[p.name + "_channel"] : (imp != null && imp.getNChannels() > 1 ? imp.getChannel() : 1)
    addItem(info, p.name + "_channel", Integer, [label: p.label + " channel", required: false, min: 1, max: MAX_CHANNELS, step: 1, default: start as Integer,
                                                description: "Channel of the image to use (1 = first). The tool receives only this channel" + (imp != null && imp.getNChannels() > 1 ? "; the chosen image has " + imp.getNChannels() : "")])
}

/** The dialog's rows in order: [heading: text] for each group and for the advanced block, [parameter: p] for each parameter. */
List dialogRows(List inputs) {
    def rows = [], lastGroup = null, advancedShown = false
    presentationOrder(inputs).each { p ->
        if (p.advanced && !advancedShown) { advancedShown = true; rows << [heading: "Advanced settings"]; lastGroup = null }
        if (p.group && p.group != lastGroup) rows << [heading: p.group as String]
        lastGroup = p.group ?: lastGroup
        rows << [parameter: p]
    }
    return rows
}

/** image parameter -> the pixel-size parameters that follow its calibration (schema: pixel_size_of). */
Map pixelSizeLinks(Map tool) {
    def links = [:]
    tool.inputs.findAll { it.pixel_size_of }.each { links.get(it.pixel_size_of, []) << it.name }
    return links
}

/** The window each image parameter starts on: the window it had in the run before, when the form comes back after a run and that window is still open; else the
 *  harness's; else the i-th image parameter defaults to the i-th open image (the last one repeats). */
Map defaultImageTitles(Map tool, List<String> openImages, Map carried = [:]) {
    def titles = [:]
    tool.inputs.findAll { it.type in ["image", "labels"] }.eachWithIndex { p, i ->
        def given = hooks.overrides[p.name], before = carried[p.name]
        titles[p.name] = before && before in openImages ? before as String : given ? given as String : (openImages ? openImages[Math.min(i, openImages.size() - 1)] : null)
    }
    return titles
}

/** The harness's value for a dialog key, or `fallback` when it did not set one. */
def overrideOr(String key, def fallback) { return hooks.overrides.containsKey(key) ? hooks.overrides[key] : fallback }

/** Build the tool dialog from the schema. Returns [info, links, states]. `previous` is the run before ([values, states, status]) when the form comes back
 *  after a run (issue #58): the form then starts from its values (carriedValues, startFromPrevious). */
// groovylint-disable-next-line FactoryMethodName
List buildToolDialog(Map tool, List<String> openImages, Map choiceLists = [:], Map previous = null) {
    def info = newInfo(tool.label)
    def links = pixelSizeLinks(tool)                         // image param -> [pixel-size params]
    def carried = previous ? carriedValues(tool, previous) : [:]
    def context = [openImages: openImages, choiceLists: choiceLists, linkedImages: links.keySet().toList(), linkedFields: links.values().flatten().toList(),
                   defaultTitle: defaultImageTitles(tool, openImages, carried), states: [:], tool: tool, carried: carried]
    if (openImages && tool.inputs.any { it.type in ["image", "labels"] }) {
        // also keeps SciJava from replacing a one-image dialog by a bare file chooser (the open image is auto-resolved)
        addItem(info, "image_source_note", String, [label: "Image source", message: true, required: false,
                                                    default: "Images are taken from the open windows. To use a file instead, choose it in the matching '(or file)' field."])
    }
    if (tool.description)                                    // the tool's description above the form, as in the other hosts
        addItem(info, "tool_description", String, [label: "Description", message: true, required: false, default: tool.description as String])
    int headings = 0
    dialogRows(tool.inputs).each { row ->
        if (row.heading) addItem(info, "heading_" + (headings++), String, [label: row.heading, message: true, required: false, default: "— " + row.heading + " —"])
        else addParameterItems(info, row.parameter, context)
    }
    if (previous) startFromPrevious(info, context.states, carried, previous.states ?: [:])
    return [info, links, context.states]
}

/** The dialog keys of one parameter: its field and the boxes that go with it. */
List<String> fieldNames(Map p) { return [p.name, "set_" + p.name, "use_" + p.name, "selection_" + p.name, p.name + "_file", p.name + "_channel"] }

/** The values of the run before that the form which comes back after a run starts from (issue #58): all of them except
 *  - an image's "(or file)" field: it starts empty, so that the image follows the open windows again (a file left there would silently beat the open image);
 *  - after a run that succeeded, the fields of a parameter declared `clear_after_run`: back to their default (PROTOCOL.md, for hosts that keep values between runs). */
Map carriedValues(Map tool, Map previous) {
    def dropped = [] as Set
    tool.inputs.each { p ->
        if (p.type in ["image", "labels"]) dropped << (p.name + "_file")
        if (p.clear_after_run && previous.status == "COMPLETE") dropped.addAll(fieldNames(p))
    }
    return (previous.values ?: [:]).findAll { name, value -> !(name in dropped) }
}

/** Start each field of the form that comes back after a run from the value it was given (`carried`), where that value still fits the field:
 *  - a dropdown whose list no longer holds it (an image window that was closed, a ChoicesFrom list asked again) keeps its own start;
 *  - a pixel size linked to its image keeps a value the person typed (as a typed value always is); one that followed the image follows it again;
 *  - notes and headings are not values. */
void startFromPrevious(MutableModuleInfo info, Map states, Map carried, Map previousStates) {
    info.inputs().each { item ->
        String name = item.getName()
        if (item.getVisibility() == org.scijava.ItemVisibility.MESSAGE || !carried.containsKey(name)) return
        def value = carried[name]
        if (states.containsKey(name)) {
            if (previousStates[name]?.state == "user") { item.setDefaultValue(value); states[name] = new LinkedHashMap(previousStates[name] as Map) }
            return
        }
        if (value != null && !item.getType().isInstance(value)) return      // not the field it was (the form is built again from what is open now)
        if (item.getChoices() && !(value in item.getChoices())) return
        item.setDefaultValue(value)
    }
}

/** The label of an input's own row: with an ⓘ after it when the input has a description (one that is not only spaces), which SciJava shows on hover (Tools #147). */
String helpLabel(String label, Object description) {
    return description != null && description.toString().trim() ? label + " " + HELP_MARKER : label
}

/** The dialog items of one parameter: an optional "Set" box for nullable ones, then the field(s) its type needs. */
void addParameterItems(MutableModuleInfo info, Map p, Map context) {
    def base = [label: helpLabel(p.label + (p.unit ? " (" + p.unit + ")" : ""), p.description), description: p.description, required: p.required]
    if (p.nullable && !p.pixel_size_of && p.type in ["string", "integer", "float", "choice", "boolean"]) {   // optional with no default: "unset" must stay possible (a linked pixel size is unset when its image has none)
        addItem(info, "set_" + p.name, Boolean, [label: "Set " + p.label.toLowerCase(), required: false, default: overrideOr("set_" + p.name, false)])
    }
    def overridden = hooks.overrides.containsKey(p.name)
    def override = overridden ? hooks.overrides[p.name] : null
    switch (p.type) {
        case ["image", "labels"]: addImageItems(info, p, base, context); break
        case ["table", "file"]:
            addItem(info, p.name, File, base + [default: override ? new File(override as String) : null]); break
        case "folder":
            addItem(info, p.name, File, base + [default: override ? new File(override as String) : null]).setWidgetStyle("directory"); break
        case "string": addStringItem(info, p, base, override, context.choiceLists); break
        case "boolean":
            addItem(info, p.name, Boolean, base + [default: overridden ? override : (p.default ?: false)]); break
        case "choice":
            def start = overridden ? override : (p.default != null ? p.default : p.choices[0])
            def choiceItem = addItem(info, p.name, String, base + [choices: p.choices.collect { it.toString() }, default: start.toString()])
            if (p.widget == "radio" && !p.nullable) choiceItem.setWidgetStyle("radioButtonHorizontal")   // Widget("radio")
            break
        case "integer": addIntegerItem(info, p, base, overridden, override); break
        case "float": addFloatItem(info, p, base, overridden, override, context); break
        default:
            throw new IllegalArgumentException("parameter '" + p.name + "' has the unsupported type '" + p.type + "'")
    }
}

/** The declared choice whose text is `text`, or null. Choices are typed (Literal[1, 2, 3] means the numbers 1, 2, 3, which the worker
 *  insists on) while a dialog or a macro only has text: the text is mapped back to the declared value. */
def declaredChoice(Map p, def text) { return p.choices.find { it.toString() == text?.toString() } }

/** The declared choices as the worker writes them in `must be one of [...]` (a Python list: text in quotes, numbers as they are). */
String choicesText(Map p) { return "[" + p.choices.collect { pythonLiteral(it) }.join(", ") + "]" }

/** The value to send for a choice: the declared choice that `text` names (the worker's refusal, in its words, when there is none). */
def typedChoice(Map p, def text) {
    if (declaredChoice(p, text) == null) throw new IllegalArgumentException("'" + p.name + "' must be one of " + choicesText(p))
    return declaredChoice(p, text)
}

/** Whether `number` is within the 32-bit range. */
boolean fitsInt(def number) { return number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE }

/** The declared bounds of an integer parameter, kept within +-(2**53 - 1) (see LCNumbers.integerLimits). */
Map integerLimits(Map p) { return lib("LCNumbers").integerLimits(p) as Map }

/** A sentence for the description of a number field: what it takes, so that a person who types a number beyond it knows why it is refused (the box does not cut it). */
String numberHint(Map p, boolean whole) {
    List<String> words = []
    if (p.minimum != null && p.maximum != null) words << ("From " + p.minimum + " to " + p.maximum + ".")
    else if (p.minimum != null) words << ("At least " + p.minimum + ".")
    else if (p.maximum != null) words << ("At most " + p.maximum + ".")
    words << (whole ? "Whole numbers up to +-" + lib("LCNumbers").FORM_INTEGER_MAX + "." : "Numbers up to +-" + lib("LCNumbers").FLOAT_LIMIT_TEXT + ".")
    return words.join(" ") + " A value beyond a limit is refused, never changed."
}

/** A number parameter: a text field (the value is exactly what is typed; nothing is cut or rounded: it is checked, and refused if it is beyond a limit, when OK is clicked).
 *  `Widget("slider")` with both bounds keeps a numeric slider, which cannot hold a number outside its own range. */
void addNumberItem(MutableModuleInfo info, Map p, Map base, boolean whole, def start) {
    String description = [p.description, numberHint(p, whole)].findAll { it }.join(" ")
    if (p.widget == "slider" && !p.nullable && p.minimum != null && p.maximum != null) {
        def limits = integerLimits(p)
        def wide = whole && [start, p.minimum, p.maximum].any { it != null && !fitsInt(it) }
        def item
        if (whole) {
            item = addItem(info, p.name, wide ? Long : Integer, base + [default: wide ? start as long : start as Integer, step: 1,
                                                                        min: wide ? limits.minimum : limits.minimum as Integer, max: wide ? limits.maximum : limits.maximum as Integer])
        } else {
            item = addItem(info, p.name, Double, base + [default: start as Double, min: p.minimum as Double, max: p.maximum as Double, step: FLOAT_STEP])
        }
        item.setWidgetStyle("slider")
        return
    }
    addItem(info, p.name, String, base + [description: description, default: lib("LCNumbers").startText(start)])
}

/** Integer parameter: text-backed (see addNumberItem). It starts at the harness's value, the declared default, or the allowed value nearest to 0. */
void addIntegerItem(MutableModuleInfo info, Map p, Map base, boolean overridden, def override) {
    def limits = integerLimits(p)
    def start = Math.max(limits.minimum ?: Long.MIN_VALUE, Math.min(limits.maximum ?: Long.MAX_VALUE, startNumber(p, overridden, override) as long))
    addNumberItem(info, p, base, true, start)
}

/** The starting value of a number field: the harness's, else the declared default, else (a number without one) 0 moved into [minimum, maximum]:
 *  the nearest allowed value, so that a required number never starts outside its own bounds (same rule as the QuPath form). */
def startNumber(Map p, boolean overridden, def override) {
    if (overridden) return override
    if (p.default != null) return p.default
    if (p.minimum != null && p.minimum > 0) return p.minimum
    if (p.maximum != null && p.maximum < 0) return p.maximum
    return 0
}

/** Image / labels parameter: the chooser of open windows, the "(or file)" field, and the extras (selection, "use" box, channel). */
void addImageItems(MutableModuleInfo info, Map p, Map base, Map context) {
    def openImages = context.openImages
    def slot = context.linkedImages.indexOf(p.name)
    def fileOverride = hooks.overrides[p.name + "_file"]
    def defaultTitle = context.defaultTitle[p.name]
    if (p.region_of) {                           // RegionOf: the ROI / ROI Manager selection of the named image can be the value
        addItem(info, "selection_" + p.name, Boolean, [label: "Use the selection as " + p.label.toLowerCase(), required: false,
                                                       description: "Send the ROI of the image (or the ROIs selected in the ROI Manager: several are labels 1, 2, 3...) as the region",
                                                       default: overrideOr("selection_" + p.name, false)])
    }
    if (openImages) {
        if (!p.required) {                       // SciJava image choosers cannot be empty
            addItem(info, "use_" + p.name, Boolean, [label: "Use " + p.label.toLowerCase(), required: false, default: overrideOr("use_" + p.name, false), callback: slot >= 0 ? "syncImage" + slot : null])
        }
        addItem(info, p.name, String, base + [choices: openImages, default: defaultTitle, callback: slot >= 0 ? "syncImage" + slot : null])
        addItem(info, p.name + "_file", File, [label: p.label + " (or file)", required: false,
                                               description: "Read the image from a file instead of the open image above (leave empty to use the open image)",
                                               default: fileOverride ? new File(fileOverride as String) : null,
                                               callback: slot >= 0 ? "syncFile" + slot : null])
        if (p.pick_channel) addChannelItem(info, p, defaultTitle, hooks.overrides)
    } else {                                     // nothing open: the file is the only way to give an image
        addItem(info, p.name + "_file", File, base + [description: p.description ?: "No image is open - choose a file",
                                                      default: fileOverride ? new File(fileOverride as String) : null,
                                                      callback: slot >= 0 ? "syncFile" + slot : null])
        if (p.pick_channel) addChannelItem(info, p, null, hooks.overrides)
    }
}

/** String parameter: a dropdown when ChoicesFrom answered, otherwise the plain text field. */
void addStringItem(MutableModuleInfo info, Map p, Map base, def override, Map choiceLists) {
    def options = choiceLists[p.name]
    def held = (override ?: p.default) as String                // a value the parameter already holds (its default, or a remembered one) stays selectable even when the source does not list it: never silently replaced
    if (options && held && !options.contains(held)) options = [held] + options
    if (options && p.nullable) options = [""] + options    // no answer pre-selected: ticking "Set" with the blank entry is refused by the tool, not silently answered
    if (options) addItem(info, p.name, String, base + [choices: options, default: options.contains(override) ? override : options.contains(p.default) ? p.default : options[0]])
    else addItem(info, p.name, String, base + [default: override ?: p.default ?: ""])
}

/** Float parameter. One linked to an image by PixelSizeOf follows that image's calibration (addLinkedFloatItem); any other is a plain number field. */
// groovylint-disable-next-line ParameterCount
void addFloatItem(MutableModuleInfo info, Map p, Map base, boolean overridden, def override, Map context) {
    if (p.pixel_size_of) {
        addLinkedFloatItem(info, p, base, overridden, override, context)
        return
    }
    def value = overridden ? override : p.default
    addNumberItem(info, p, base, false, (value != null ? value : startNumber(p, false, null)) as Double)
}

/** The source a pixel-size field starts from: the file given for its image (a file wins), else the image the chooser starts on (an optional image only when it is used). */
Map initialSource(Map p, Map context) {
    def imageName = p.pixel_size_of as String
    def fileOverride = hooks.overrides[imageName + "_file"]
    if (fileOverride) return [kind: "file", file: new File(fileOverride as String)]
    def parameter = context.tool.inputs.find { it.name == imageName }
    def carried = context.carried ?: [:]                    // the form that comes back after a run: its "use" box starts as it was
    def used = carried.containsKey("use_" + imageName) ? carried["use_" + imageName] : hooks.overrides["use_" + imageName]
    if (parameter != null && !parameter.required && !used) return null
    def image = context.openImages && context.defaultTitle[imageName] ? LCModule.imageOf(context.defaultTitle[imageName] as String) : null
    return image == null ? null : [kind: "image", image: image]
}

/** A pixel-size field linked to an image (PixelSizeOf): the calibration of that image or file when it has one (`auto`), else empty (`unset`, the box shows 0 and the run is blocked until
 *  a value is entered). A declared default is never a stand-in (it was written for the author's example image); a value the harness or a macro gives for it counts as entered (`user`). */
// groovylint-disable-next-line ParameterCount
void addLinkedFloatItem(MutableModuleInfo info, Map p, Map base, boolean overridden, def override, Map context) {
    def imageName = p.pixel_size_of as String
    def source = initialSource(p, context)
    def found = LCModule.calibrationOf(source)
    if (found.warning) { lcLog("WARNING", imageName + ": " + found.warning); IJ.log("LabConstrictor: " + imageName + ": " + found.warning) }
    def state = LCModule.unset(), value = 0.0d
    if (found.known) { value = found.value as double; state = [state: "auto", value: value, source: source.kind] }
    else if (overridden && override != null && (override as double) > 0.0d) { value = override as double; state = [state: "user", value: value, source: "user"] }
    else {
        def sentence = LCCalibration.message("calibration_unknown_tooltip", [of: imageName])
        lcLog("INFO", sentence)
        IJ.log("LabConstrictor: " + sentence)
    }
    context.states[p.name] = state
    def description = [p.description, state.state == "unset" ? LCCalibration.message("calibration_unknown_tooltip", [of: imageName]) : null].findAll { it }.join(" ")
    def slot = context.linkedFields.indexOf(p.name)
    addItem(info, p.name, Double, base + [description: description, default: value, min: 0.0d, max: p.maximum as Double, step: FLOAT_STEP, callback: slot >= 0 && slot < MAX_LINKED_FIELDS ? "edited" + slot : null])
}

// ---- remembered values and ChoicesFrom (dropdowns filled by asking another tool of the app)
/** Names of the parameters that some ChoicesFrom of the app depends on: the only values kept between runs. */
Set<String> dependsNames(Map app) {
    def names = [] as Set
    app.schema.tools.each { tool -> tool.inputs.each { p -> if (p.choices_from?.depends instanceof List) names.addAll(p.choices_from.depends) } }
    return names
}

/** Where the remembered ChoicesFrom values of an app are kept (<home>/state/<app>.json). */
File stateFile(Map app) { return new File(new File(lcHome(), "state"), slug(app.name as String) + ".json") }

/** The remembered values of an app, or an empty map when there are none or the file cannot be read (logged). */
Map readState(Map app) {
    try {
        def file = stateFile(app)
        def data = file.isFile() ? new JsonSlurper().parseText(file.text) : [:]
        return data instanceof Map ? data : [:]
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {
        // intended fallback: no remembered values (ChoicesFrom then shows a text field); broad because the file is whatever was left on disk
        lcLog("WARNING", "could not read the remembered values (starting without them): " + problem, problem)
        return [:]
    }
}

/** Keep the values of the parameters ChoicesFrom depends on, so the next dialog can ask the source tool (Fiji builds the dialog before anything is typed). */
void rememberDepends(Map app, Map tool, Map inputs) {
    try {
        def keep = dependsNames(app)
        def now = tool.inputs.findAll { it.name in keep && inputs[it.name] instanceof String }.collectEntries { [(it.name): inputs[it.name]] }
        if (!now) return
        def state = readState(app) + now
        def file = stateFile(app)
        file.parentFile.mkdirs()
        file.text = groovy.json.JsonOutput.toJson(state)
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) { lcLog("WARNING", "could not remember the values (the next dialog will not know them): " + problem, problem) }
}

/** The values of the parameters a ChoicesFrom depends on (the harness's, else the remembered ones), or null while one of them is not known yet. */
Map choiceRequest(Map tool, Map p, Map state) {
    def request = [:]
    for (name in p.choices_from.depends) {
        def value = hooks.overrides.containsKey(name) ? hooks.overrides[name] : state[name]
        def type = tool.inputs.find { it.name == name }?.type
        if (!(value instanceof String) || !value || (type == "folder" && !new File(value).isDirectory())) {   // intended fallback: not known yet, so a text field
            lcLog("INFO", "choices of '" + p.name + "' not asked yet: '" + name + "' has no usable value (text field)")
            return null
        }
        request[name] = value
    }
    return request
}

/** What one ChoicesFrom needs, or why there is nothing to ask: [options: List] when the harness gave them, [question: [param, script, inputs, field], job: folder] to be asked of
 *  the source tool, or null (the parameter stays a text field, said in the log). Nothing is run here. */
Map choiceQuestion(Map app, Map tool, Map p, Map state) {
    def source = app.schema.tools.find { it.id == p.choices_from.tool }
    def given = hooks.overrides.containsKey("_choices_" + p.name) ? hooks.overrides["_choices_" + p.name] : null
    if (given instanceof List) return [options: given]
    if (source == null || !(p.choices_from.depends instanceof List)) {
        lcLog("WARNING", "choices of '" + p.name + "' cannot be asked: the source tool '" + p.choices_from.tool + "' is not in the app or 'depends' is not a list (text field)")
        return null
    }
    def request = choiceRequest(tool, p, state)
    if (request == null) return null
    def jobDir = Files.createTempDirectory("lcchoices_fiji_").toFile()
    request[JOB_DIR_KEY] = jobDir.path
    return [question: [param: p.name, script: TOOL_PREFIX + source.id, inputs: request, field: p.choices_from.field ?: "choices"], job: jobDir]
}

/** Ask all the questions of one dialog (see LCLookups): one at a time, one worker for all of them, each bounded by the time limit and by Esc, the worker closed when the last
 *  is answered. Returns param -> the options it answered (null when none: the parameter stays a text field, and the log says why). One failing source tool breaks nothing. */
Map askChoices(Map app, List<Map> questions) {
    if (!questions) return [:]
    Map<String, Object> options = [timeoutMs: (hooks.lookupTimeoutMs() ?: LOOKUP_TIMEOUT_MS) as long, graceMs: CANCEL_GRACE_MS as long, escape: { IJ.escapePressed() },
                                   whileWaiting: { long elapsed -> hooks.whileWaiting(elapsed) }, log: { String level, String message, Throwable problem -> lcLog(level, message, problem) }]
    // groovylint-disable-next-line ExplicitLinkedListInstantiation
    def output = new LinkedList<String>()                    // the worker's stderr tail (newWorkerService keeps it with removeFirst)
    lcLog("INFO", "starting the lookup worker for " + app.name + ": " + questions.size() + " question(s), one at a time")
    IJ.resetEscape()                                         // an Esc pressed before the questions began is not a Cancel of them
    Map<String, Map<String, Object>> answers = lib("LCLookups").ask(questions.collect { it.question as Map<String, Object> }, options,
                                                                    { lcLog("INFO", "lookup worker started for " + app.name); newWorkerService(app, output) }, { Service service -> closeWorker(service) }) as Map
    def lists = [:]
    questions.each { Map q ->
        def answer = answers[q.question.param as String]
        if (answer == null) return                                       // never asked: the worker could not be made (said by the exception below)
        def options2 = (answer.options as List) ?: null
        if (answer.status != "COMPLETE") lcLog("WARNING", "choices of '" + q.question.param + "' not available: " + (answer.error ?: answer.status))
        lists[q.question.param] = options2
    }
    return lists
}

/** ChoicesFrom parameters of `tool` -> their options, asked of the source tool with the values of the previous run; unanswered ones are left out (text field). */
Map choiceListsFor(Map app, Map tool) {
    def lists = [:], questions = [], jobs = []
    def state = null
    tool.inputs.findAll { it.choices_from instanceof Map }.each { p ->
        state = state ?: readState(app)
        try {
            def asked = choiceQuestion(app, tool, p, state)
            if (asked?.options != null) lists[p.name] = asked.options
            else if (asked != null) { questions << asked; jobs << asked.job }
        // groovylint-disable-next-line CatchException
        } catch (Exception problem) {          // broad on purpose: one parameter that cannot be asked about must not break the dialog; its field stays a text field
            lcLog("WARNING", "could not get the choices of '" + p.name + "': " + problem, problem)
            IJ.log("LabConstrictor: could not get the choices of '" + p.label + "' (" + problem + "); type the value instead")
        }
    }
    try {
        askChoices(app, questions).each { name, options -> if (options != null) lists[name] = options }
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {              // the worker could not be made or asked: every field of the questions stays a text field
        lcLog("WARNING", "could not get the choices (" + questions*.question.param.join(", ") + "): " + problem, problem)
        IJ.log("LabConstrictor: could not get the choices (" + problem + "); type the values instead")
    } finally {
        jobs.each { removeFolder(it as File, "job folder of the choices request") }
    }
    return lists
}

/** What the dialog offered, for the harness: item names, choices, widget styles and defaults. */
void describeDialog(Map summary, def info) {
    summary.dialog_inputs = info.inputs().collect { it.getName() }
    summary.dialog_choices = info.inputs().findAll { it.getChoices() }.collectEntries { [(it.getName()): it.getChoices() as List] }
    summary.dialog_styles = info.inputs().findAll { it.getWidgetStyle() }.collectEntries { [(it.getName()): it.getWidgetStyle()] }
    summary.dialog_defaults = info.inputs().findAll { it.getChoices() }.collectEntries { [(it.getName()): it.getDefaultValue()] }
    summary.dialog_messages = info.inputs().findAll { it.getVisibility() == org.scijava.ItemVisibility.MESSAGE }.collectEntries { [(it.getName()): it.getDefaultValue()] }
}

/** The way out of an interactive request that the person cancelled: nothing is run. */
Map cancelled(Map summary) {
    IJ.showStatus("LabConstrictor: cancelled")
    IJ.log("LabConstrictor: cancelled, nothing was run")
    lcLog("INFO", "the request was cancelled in a dialog: nothing was run")
    return [aborted: true, result: hooks.finish(summary + [cancelled: true, status_line: "LabConstrictor: cancelled"])]
}

/** The way out of a window shown after a run (issue #58: the form that came back, or a chooser reached with Back): the person is done. The status bar and the
 *  Log say nothing more was run, not "cancelled": the run before it did finish. `what` names the window for the log. */
Map closed(Map summary, String what) {
    IJ.showStatus("LabConstrictor: done, nothing more was run")
    IJ.log("LabConstrictor: done, nothing more was run")
    lcLog("INFO", what + " was closed after the runs: nothing more is run")
    return [aborted: true, result: hooks.finish(summary + [closed: true, status_line: "LabConstrictor: done, nothing more was run"])]
}

// ---- the app and tool picked last: the choosers start on them next time (issue #58)
/** Where the app and tool picked last are kept (<home>/state/last_tool.json). */
File lastToolFile() { return new File(new File(lcHome(), "state"), "last_tool.json") }

/** The app and tool picked last ([app: name, tool: id]), or an empty map when there are none or the file cannot be read (logged). */
Map readLastTool() {
    try {
        def file = lastToolFile()
        def data = file.isFile() ? new JsonSlurper().parseText(file.getText("UTF-8")) : [:]
        return data instanceof Map ? data : [:]
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {
        // intended fallback: the choosers start on their first entry; broad because the file is whatever was left on disk
        lcLog("WARNING", "could not read the app and tool picked last (the choosers start on the first entry): " + problem, problem)
        return [:]
    }
}

/** Keep the app and tool just picked, so that the choosers start on them next time. Never breaks a run. */
void rememberLastTool(String appName, Map tool) {
    try {
        def file = lastToolFile()
        file.parentFile.mkdirs()
        file.setText(groovy.json.JsonOutput.toJson([app: appName, tool: tool.id]), "UTF-8")
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) { lcLog("WARNING", "could not keep the app and tool picked (the choosers will not start on them next time): " + problem, problem) }
}

/** The chooser entry of the tool `id` (`choices` from toolChoices), or null when the app has no such tool (any more). */
String toolChoiceOf(List choices, def id) { return id == null ? null : choices.find { it[1].id == id }?.getAt(0) as String }

/** The name `app` is registered under in `found`. */
String appNameOf(Map found, Map app) { return found.apps.find { it.value.is(app) }?.key as String }

/** Interactive run: the app chooser, the tool chooser and the tool's form, one after the other; the choosers start on the app and tool picked last (issue #58). Back goes one
 *  window back (windowBefore). `from` starts at a later window after Back on the form that came back: [step: "tool" | "app", app: name, tool: id, typed, ran: true].
 *  `typed` keeps, per app and tool, what a form held when Back was pressed: picking that tool again starts its form from it. After runs (`ran`) a Cancel ends them (`closed`).
 *  Returns [app, tool, module], or [aborted: true, result: ...] when cancelled. */
Map requestFromDialog(Map found, Map summary, Map from = [:]) {
    def appNames = found.apps.keySet().toList().sort()
    def typed = from.typed ?: [:]
    def last = readLastTool()
    String step = from.step ?: "app"
    String appName = from.app ?: last.app as String
    def toolId = from.tool ?: (last.app == appName ? last.tool : null)
    Map request = null
    while (request == null) {
        if (step == "app") {
            def picked = pickOne("LabConstrictor", "Application", appNames, hooks.preferred("app") ?: appName)
            if (picked == null) return from.ran ? closed(summary, "the app chooser") : cancelled(summary)
            if (picked != appName) {     // another app: its chooser starts on the tool picked last there (none: the first)
                last = readLastTool()
                toolId = last.app == picked ? last.tool : null
            }
            appName = picked
            step = "tool"
        }
        def app = found.apps[appName]
        def choices = toolChoices(app)
        if (step == "tool") {
            def picked = pickOne("LabConstrictor: " + app.display_name, "Tool", choices.collect { it[0] as String }, hooks.preferred("tool") ?: toolChoiceOf(choices, toolId),
                                 windowBefore("tool", appNames.size(), choices.size()) != null)
            if (picked == null) return from.ran ? closed(summary, "the tool chooser of " + appName) : cancelled(summary)
            if (picked.is(BACK)) {
                step = "app"
            } else {
                toolId = choices.find { it[0] == picked }[1].id
                step = "form"
            }
        }
        if (step == "form") {
            def tool = choices.find { it[1].id == toolId }[1] as Map
            rememberLastTool(appName, tool)
            String key = appName + "/" + tool.id
            def asked = askTool(app, tool, summary, [typed: typed[key], ran: from.ran, back: windowBefore("form", appNames.size(), choices.size()) != null])
            if (asked.back) {
                typed[key] = asked.typed
                step = windowBefore("form", appNames.size(), choices.size())
            } else {
                request = asked
            }
        }
    }
    return request
}

/** Show the form of `tool` and record the run. `o.previous` is the run before ([values, states, status]) when the form comes back after a run (issue #58): it then starts
 *  from that run's values. `o.typed` is what this form held when Back was pressed on it ([values, states]): it then starts from that (nothing ran, so clear_after_run keeps
 *  its value). After runs (`o.ran`, or a `previous`) Cancel ends them (`closed`). `o.back` offers Back. Returns [app, tool, module], [back: true, typed] after Back, or
 *  [aborted: true, result: ...]. */
Map askTool(Map app, Map tool, Map summary, Map o = [:]) {
    boolean ran = o.ran || o.previous != null
    summary.unit_catalog = useUnitCatalog(app)
    def openChoices = LCModule.openImageChoices()                      // one entry per window, also when two share a title
    def openImages = openChoices.keySet() as List<String>
    Map<String, Integer> imageIds = openChoices.collectEntries { String label, ImagePlus imp -> [(label): imp.getID()] } as Map<String, Integer>
    def dialogStarted = System.nanoTime()
    def (info, links, states) = buildToolDialog(tool, openImages, choiceListsFor(app, tool), (o.typed ?: o.previous) as Map)
    summary.timings.dialog_construction_s = (System.nanoTime() - dialogStarted) / NANOS_PER_SECOND
    describeDialog(summary, info)
    summary.calibration_states_initial = states
    def module = harvest(info, tool.label, [links: links, tool: tool, states: states, back: o.back, imageIds: imageIds])
    if (module?.back) return [back: true, typed: [values: new LinkedHashMap(module.getInputs()), states: module.states ?: [:], status: null]]
    if (ran && (module == null || module.canceled)) return closed(summary, "the form of '" + tool.id + "'")   // also a form SciJava closed by itself: never a loop of runs nobody asked for
    if (module == null) return cancelled(summary)
    if (ran) newMacroLine()
    recordRun(app, tool, module)
    return [app: app, tool: tool, module: module]
}

/** The run that comes next is its own line of the Macro Recorder: the line of the run before is written first. Without a command being recorded the options
 *  of the run before are dropped, so that two runs never mix in one line. */
void newMacroLine() {
    try {
        if (!Recorder.record) return
        def command = Recorder.getCommand()
        if (command == null) { Recorder.resetCommandOptions(); return }
        Recorder.saveCommand()
        Recorder.setCommand(command)
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {            // broad on purpose: recording must never break a run, but the failure is not hidden
        lcLog("WARNING", "could not start a new macro line for the next run: " + problem, problem)
        IJ.log("LabConstrictor: the next run could not be recorded on its own macro line (" + problem + ")")
    }
}

/** The summary of one run, filled as it goes (the harness reads it; it is the script's result). */
Map newSummary() { return [timings: [:]] }

/** After a run started from the menu, the same tool's form comes back with the values of that run until the person presses Cancel (issue #58): a tool used again and
 *  again (a game round, another parameter, the next image) needs no menu and no choosers each time. Every run has its own summary, record and macro line. Back on that
 *  form goes to the tool chooser (or the app chooser): the tool picked there runs and its form comes back in turn. */
def runAgain(Map found, Map request, Map summary, def result) {
    def last = request, lastSummary = summary, lastResult = result
    def typed = [:]              // app/tool -> what its form held when Back was pressed (requestFromDialog)
    boolean going = true
    while (going) {
        if (!comesBack(last.tool, lastSummary)) break
        def next = newSummary()
        int apps = found.apps.size(), tools = toolChoices(last.app).size()
        def again = askTool(last.app, last.tool, next, [previous: [values: new LinkedHashMap(last.module.getInputs()), states: last.module.states ?: [:], status: lastSummary.status],
                                                        back: windowBefore("form", apps, tools) != null])
        if (again.back) {
            String appName = appNameOf(found, last.app)
            typed[appName + "/" + last.tool.id] = again.typed
            again = requestFromDialog(found, next, [step: windowBefore("form", apps, tools), app: appName, tool: last.tool.id, typed: typed, ran: true])
        }
        if (again.aborted) {
            going = false
            lastResult = again.result
        } else {
            lastResult = runRequest(again.app, again.tool, again.module, next)
            last = again
            lastSummary = next
        }
    }
    return lastResult
}

/** Whether the form of `tool` comes back after the run summed up in `summary`: always, unless the tool says `run_again: false` (@tool(run_again=False), a long
 *  training for example) and the run completed. After a failed or cancelled run the form still comes back, so the person can fix a value and try again. */
boolean comesBack(Map tool, Map summary) {
    return !(tool.run_again == false && summary.status == "COMPLETE")
}

// ---- the request: harvested values -> files and values for the worker
/** One channel of a (hyper)stack as a plain image, at the current Z and T: what a tool declared with PickChannel receives. */
ImagePlus channelOf(ImagePlus imp, int channel, String label) {
    if (channel < 1 || channel > imp.getNChannels())
        throw new IllegalArgumentException("'" + label + "': channel " + channel + " was asked for, but the image has " + imp.getNChannels() + " channel" + (imp.getNChannels() == 1 ? "" : "s"))
    def plane = imp.getNChannels() == 1 ? imp.getProcessor() : imp.getStack().getProcessor(imp.getStackIndex(channel, imp.getSlice(), imp.getFrame()))
    def single = new ImagePlus(imp.getTitle(), plane.duplicate())
    single.setCalibration(imp.getCalibration())
    return single
}

/** The label image of `rois` on a width x height grid, in the pixel grid of the exported image (SPEC_WRONG_SCIENCE 1.2.1): label i + 1 where the centre of a pixel lies
 *  inside ROI i, 0 elsewhere. ImageJ ROIs are pixel based: the calibration (scale and origin) of the image is never applied to them. */
ij.process.ShortProcessor regionMask(List rois, int width, int height) {
    def mask = new ij.process.ShortProcessor(width, height)
    rois.eachWithIndex { roi, i -> mask.setValue(i + 1); mask.fill(roi) }
    return mask
}

/** The planes the ROIs of a selection sit on, as [channel, z, t, stack position]; a ROI with no plane (all zero) belongs to every plane and counts for none. */
Set selectionPlanes(List rois) {
    return rois.collect { roi -> [roi.getCPosition(), roi.getZPosition(), roi.getTPosition(), roi.getPosition()] }.findAll { plane -> plane.any { it > 0 } }.toSet()
}

/** RegionOf: the ROIs selected in the ROI Manager (else the ROI of the image) as a label image the size of the image the region
 *  belongs to: labels 1..N, 0 outside. Whatever makes that impossible is said to the person, never guessed around. */
File selectionMask(Map p, Map tool, def module, File jobDir) {
    def label = p.label as String, owner = tool.inputs.find { it.name == p.region_of }
    if (module.getInput(p.region_of + "_file"))
        throw new IllegalArgumentException("'" + label + "': the selection belongs to an open image, but a file was chosen for '" + owner.label + "': open the image, or untick the selection")
    def imp = module instanceof LCModule ? (module as LCModule).chosenImage(module.getInput(p.region_of)) : LCModule.imageOf(module.getInput(p.region_of))
    if (imp == null) throw new IllegalArgumentException("'" + label + "': choose the open image it belongs to ('" + owner.label + "')")
    def manager = ij.plugin.frame.RoiManager.getInstance2()
    def rois = (manager?.getSelectedIndexes() ?: [] as int[]).collect { manager.getRoi(it) }.findAll { it != null }
    if (!rois && imp.getRoi() != null) rois = [imp.getRoi()]
    if (!rois) throw new IllegalArgumentException("'" + label + "': nothing is selected: draw a region on '" + imp.getTitle() + "' or select entries in the ROI Manager, or untick the selection")
    if (rois.size() > MAX_REGION_OBJECTS) throw new IllegalArgumentException("'" + label + "': " + rois.size() + " objects are selected; at most " + MAX_REGION_OBJECTS + " are supported")
    if (selectionPlanes(rois).size() > 1) {                   // one selection lies on one plane (1.2.5): the mask is a single plane of the image
        def refusal = "'" + label + "': the selected regions are on different planes of '" + imp.getTitle() + "'; select regions of one plane, or untick the selection"
        lcLog("ERROR", REFUSAL_SELECTION_PLANES + ": " + refusal)
        throw new IllegalArgumentException(refusal)
    }
    def mask = regionMask(rois, imp.getWidth(), imp.getHeight())
    if (mask.getStatistics().max == 0) throw new IllegalArgumentException("'" + label + "': the selection lies outside the image")
    def file = new File(jobDir, p.name + ".tif")
    new FileSaver(new ImagePlus(p.name, mask)).saveAsTiff(file.path)
    return file
}

/** An image parameter's value for the worker: [file the worker reads, what to remember as the image (an ImagePlus, or the path to open later), what the
 *  worker did not get that a command line cannot say (`[selection: true]` or `[channel: n]`, or null)], or null when the parameter is optional and was not given. */
List exportImage(Map p, Map tool, def module, File jobDir) {
    if (p.region_of && module.getInput("selection_" + p.name)) {   // RegionOf: the selection is the value
        def maskFile = selectionMask(p, tool, module, jobDir)
        return [maskFile.path, maskFile.path, [selection: true]]
    }
    def chosen = module.getInput(p.name + "_file") as File
    if (chosen) return exportImageFile(p, module, chosen, jobDir)   // a file wins over the open image: the worker reads it directly
    if (!p.required && !module.getInput("use_" + p.name)) return null
    return exportOpenImage(p, module, jobDir)
}

/** The file as an image, or null when Fiji cannot read it. ImageJ's own error dialog for an unreadable file is redirected to the Log window
 *  (a modal dialog would block the run), where the reason stays. */
ImagePlus openForChannel(File file) {
    IJ.redirectErrorMessages()
    try {
        return IJ.openImage(file.path)
    } finally {
        IJ.redirectErrorMessages(false)
    }
}

/** The path the worker is given: absolute. A relative path is resolved here, against the folder Fiji runs in (the same one the existence checks
 *  use), because the worker runs in the app's own folder, where the same text could be another file or none. */
String workerPath(File file) { return file.absolutePath }

/** An image given as a file: the worker reads it directly, except that PickChannel writes the chosen channel of it for the worker. */
List exportImageFile(Map p, def module, File chosen, File jobDir) {
    if (!chosen.isFile()) throw new IllegalArgumentException(coded("file_not_found", "image file not found: " + chosen.path))
    if (p.pick_channel) {                                     // PickChannel: the file's chosen channel is written for the worker
        def channelNumber = (module.getInput(p.name + "_channel") ?: 1) as int
        def opened = openForChannel(chosen)
        if (opened == null) {                                 // never fall back to the whole file: the channel the person chose would be ignored
            def message = "'" + p.label + "': could not open " + chosen.path + " to read channel " + channelNumber +
                          "; the file is not an image Fiji can read (the reason is in the Log window): choose another file or open the image"
            lcLog("ERROR", message)
            throw new IllegalArgumentException(message)
        }
        def picked = channelOf(opened, channelNumber, p.label as String)
        def channelFile = new File(jobDir, p.name + ".tif")
        new FileSaver(picked).saveAsTiff(channelFile.path)
        return [channelFile.path, workerPath(chosen), opened.getNChannels() > 1 ? [channel: channelNumber] : null]
    }
    return [workerPath(chosen), workerPath(chosen), null]     // opened later only if a result needs it (see asImage)
}

/** `message` with its error code in front, the way the worker words its own refusals: `[code] message`. */
String coded(String code, String message) { return "[" + code + "] " + message }

/** The shape the worker reads back from the TIFF saved for `imp` (numpy order, T Z C of size 1 left out as tifffile does), e.g. [3, 32, 32]. */
List<Integer> savedShape(ImagePlus imp) {
    def shape = [imp.getNFrames(), imp.getNSlices(), imp.getNChannels()].findAll { it > 1 }
    shape += [imp.getHeight(), imp.getWidth()]
    if (imp.getBitDepth() == RGB_BIT_DEPTH) shape << RGB_SAMPLES
    return shape
}

/** A parameter declared with `Axes` wants exactly that many dimensions (same refusal as the worker's, same words): no plane is ever chosen for the person. */
void checkAxes(Map p, ImagePlus imp) {
    def shape = savedShape(imp)
    if (p.axes && shape.size() != p.axes.length())
        throw new IllegalArgumentException(coded("wrong_dimensions", "'" + p.label + "' must be a " + p.axes.length() + "D image (" + p.axes + ") but got " + shape.size() +
                                                 "D with shape (" + shape.join(", ") + ")"))
}

/** Bytes of the TIFF saved for `imp`: every plane, channel and colour sample at the pixel type's size. */
long exportBytes(ImagePlus imp) {
    long bytesPerSample = imp.getBitDepth() == RGB_BIT_DEPTH ? 1L : imp.getBitDepth() / Byte.SIZE
    long samples = imp.getBitDepth() == RGB_BIT_DEPTH ? RGB_SAMPLES : 1L
    return (long) imp.getWidth() * imp.getHeight() * imp.getStackSize() * samples * bytesPerSample
}

/** An image above the export limit is refused with a clear sentence, never cropped or sent in part (same words and limit as the Napari form). */
void checkExportSize(ImagePlus imp) {
    long limit = hooks.maxExportBytes() ?: MAX_EXPORT_BYTES
    long size = exportBytes(imp)
    if (size > limit)
        throw new IllegalArgumentException(String.format(Locale.ROOT, "image '%s' is %.1f GB; exporting more than %.0f GB is not supported", imp.getTitle(), size / BYTES_PER_GB, limit / BYTES_PER_GB))
}

/** An image chosen from the open windows, saved into the job folder as TIFF (one channel for PickChannel; a tool with Axes gets exactly that many dimensions or a refusal). */
List exportOpenImage(Map p, def module, File jobDir) {
    def chosenImage = module instanceof LCModule ? (module as LCModule).chosenImage(module.getInput(p.name)) : LCModule.imageOf(module.getInput(p.name))
    if (chosenImage == null) throw new IllegalArgumentException(coded("missing_parameter", "'" + p.label + "' is required: open an image or choose a file"))
    def file = new File(jobDir, p.name + ".tif")
    if (file.canonicalFile.parentFile != jobDir.canonicalFile) throw new IllegalArgumentException("'" + p.label + "': refusing to write outside " + jobDir)
    def imp = chosenImage
    if (p.pick_channel) {                                   // PickChannel: exactly the channel that was chosen, at the current Z and T
        imp = channelOf(imp, (module.getInput(p.name + "_channel") ?: 1) as int, p.label as String)
    }
    checkAxes(p, imp)
    checkExportSize(imp)
    new FileSaver(imp).saveAsTiff(file.path)
    return [file.path, chosenImage, p.pick_channel && chosenImage.getNChannels() > 1 ? [channel: (module.getInput(p.name + "_channel") ?: 1) as int] : null]
}

/** The value of a pixel-size field for the worker, and the `_calibration` entry that says where it came from (SPEC_WRONG_SCIENCE 2.3): the value the person entered (`user`), else the
 *  calibration of the file or image that is exported, read again now (a window's calibration may have been edited since it was chosen). Unknown: a required field is refused with the
 *  shared sentence, whatever the declared default, and an Optional one is null (returns null). Returns [value (um/px), entry] or null. */
Map linkedPixelSize(Map p, Map tool, def module) {
    def imageName = p.pixel_size_of as String, state = module.states?.get(p.name)
    if (state?.state == "user") {
        def value = module.getInput(p.name) as Double
        if (value == null || !Double.isFinite(value) || value <= 0.0d) throw new IllegalArgumentException("'" + p.label + "' must be a number greater than 0, got " + value)
        def axes = ["x", "y"].collectEntries { [(it): [value: value, unit: "um", source: "user"]] }
        return [value: value, entry: [of: imageName, source: "user", axes: axes]]
    }
    def source = LCModule.sourceOf(tool, module, imageName)
    def found = LCModule.calibrationOf(source)
    if (found.warning) { lcLog("WARNING", imageName + ": " + found.warning); IJ.log("LabConstrictor: " + imageName + ": " + found.warning) }
    if (!found.known) {
        if (p.nullable) return null
        throw new IllegalArgumentException(LCCalibration.message("calibration_required", [param: p.name, of: imageName]))
    }
    def axes = ["x", "y"].collectEntries { name -> [(name): [value: found[name].value, unit: "um", source: source.kind, raw: found[name].raw]] }
    return [value: found.value as double, entry: [of: imageName, source: source.kind, axes: axes]]
}

/** Harvested values -> worker inputs. Images are saved as TIFF (calibration travels as explicit parameters). Returns [inputs, images, modifiers, frames]:
 *  `modifiers` names, per image parameter, what the worker got that a command line cannot repeat (the selection, one channel); `frames` is the frame
 *  recorded at the click for each exported image (SPEC_WRONG_SCIENCE 1.1.2), which every result is placed by. */
List exportInputs(Map tool, def module, File jobDir) {
    def inputs = [:], images = [:], modifiers = [:], frames = [:], calibration = [:]
    tool.inputs.each { p ->
        def value = module.getInput(p.name)
        switch (p.type) {
            case ["image", "labels"]:
                def exported = exportImage(p, tool, module, jobDir)
                if (exported != null) {
                    inputs[p.name] = exported[0]; images[p.name] = exported[1]; if (exported[2]) modifiers[p.name] = exported[2]
                    if (!exported[2]?.selection) frames[p.name] = frameOf(p.name, exported[1], exported[2])    // a selection is a mask, not an image: nothing is placed on it
                }
                break
            case ["table", "file"]:
                if (value) inputs[p.name] = workerPath(value as File)
                break
            case "folder":
                if (value) {
                    if (!(value as File).isDirectory()) throw new IllegalArgumentException(coded("folder_not_found", "'" + p.label + "': folder not found: " + (value as File).path))
                    inputs[p.name] = workerPath(value as File)
                }
                break
            default:
                if (p.pixel_size_of && p.type == "float") {                      // PixelSizeOf: the value and where it came from (2.3), never the declared default
                    def linked = linkedPixelSize(p, tool, module)
                    if (linked != null) { inputs[p.name] = linked.value; calibration[p.name] = linked.entry }
                    break
                }
                if (p.nullable && !module.getInput("set_" + p.name)) break      // unset: the tool receives None
                if (value != null && p.type == "choice") value = typedChoice(p, value)
                if (value instanceof String && p.type in ["integer", "float"]) value = lib("LCNumbers").fromField(p, value)   // a number field is text: checked here, refused beyond a limit
                if (value != null) inputs[p.name] = value
        }
    }
    inputs[JOB_DIR_KEY] = jobDir.path
    if (calibration) inputs[CALIBRATION_KEY] = calibration
    return [inputs, images, modifiers, frames]
}

// ---- running the worker
/** The worker process of an app (not started yet); its stderr goes to the log and, as a tail, into `workerOutput`. */
Service newWorkerService(Map app, List<String> workerOutput) {
    def command = [app.python, "-m", "labconstrictor_tools", "serve", "--module", app.module] + app.pythonpath.collectMany { ["--pythonpath", it] }
    def env = [PYTHONPATH: app.runtime_path, PYTHONNOUSERSITE: "1", PYTHONSAFEPATH: "1", PYTHONIOENCODING: "utf-8", PYTHONUNBUFFERED: "1"]
    // Appose can only add variables to the worker's environment, not remove them: what must not leak in from Fiji's own environment (the
    // conda or venv it was started from) is set to the empty string, which Python, conda and Qt read as "not set"
    SCRUBBED_ENV.findAll { System.getenv(it) != null }.each { name ->
        env[name] = ""
        lcLog("INFO", "worker environment: " + name + " is set in Fiji's environment and is emptied for the worker")
    }
    def service = new Service(new File(System.getProperty("user.dir")), env, command as String[])   // the host's working directory, like labconstrictor_tools.client
    service.debug { String line -> synchronized (workerOutput) { workerOutput << line; if (workerOutput.size() > MAX_KEPT_LINES) workerOutput.removeFirst() }; lcLog("DEBUG", "worker " + line) }
    lib("LCWorkers").hookLog = { String level, String message, Throwable problem -> lcLog(level, message, problem) }
    lib("LCWorkers").register(service)                 // every worker is known to one registry: closed once, and killed if Fiji quits first
    return service
}

/** Show the tool's progress updates in Fiji's status bar and keep the last ones in `progress`. */
void listenForProgress(def task, List progress) {
    task.listen { event ->
        if (event.responseType == Service.ResponseType.UPDATE) {
            synchronized (progress) { progress << [event.message, event.current, event.maximum]; if (progress.size() > MAX_KEPT_LINES) progress.remove(0) }
            IJ.showStatus("LabConstrictor: " + (event.message ?: "") + ESC_HINT)
            sayInCancelWindow(event.message as String)
            if (event.maximum > 0) IJ.showProgress(event.current / (double) event.maximum)
            logProgress(event.message as String)
        }
    }
}

/** Put a progress message in the Log window when it changed and PROGRESS_LOG_MS have passed since the last one; every message counts as news for the heartbeat. */
void logProgress(String message) {
    long now = System.currentTimeMillis()
    synchronized (progressLog) {
        progressLog.lastNews = now
        if (message && message != progressLog.lastMessage && now - (progressLog.lastLogged as long) >= Long.getLong("lc.fiji.progress_log_ms", PROGRESS_LOG_MS)) {
            progressLog.lastLogged = now
            progressLog.lastMessage = message
            IJ.log("LabConstrictor: " + message)
        }
    }
}

/** With no progress message for HEARTBEAT_MS, say in the Log window that the tool still runs, for how long, and how to stop it. */
void logHeartbeat(long started) {
    long now = System.currentTimeMillis()
    synchronized (progressLog) {
        if (now - (progressLog.lastNews as long) < Long.getLong("lc.fiji.heartbeat_ms", HEARTBEAT_MS)) return
        progressLog.lastNews = now
        long seconds = (long) ((now - started) / 1000L)
        IJ.log("LabConstrictor: " + progressLog.tool + " is still running (" + (seconds >= 60 ? (seconds / 60) + " min " + (seconds % 60) + " s" : seconds + " s") + " so far)" + ESC_HINT)
    }
}

/** The ends a task can have, as the events the client sends (see `watchTaskEnd`). */
@Field final List<Service.ResponseType> TASK_END_EVENTS = [Service.ResponseType.COMPLETION, Service.ResponseType.CANCELATION, Service.ResponseType.FAILURE, Service.ResponseType.CRASH]

/** A latch that opens when the task has ended AND the client has finished publishing the outcome. Appose 0.12.0 sets `task.status` to COMPLETE first and only then copies the
 *  response's outputs into `task.outputs` (`Service.Task.handle`), from the thread that reads the worker's output, and `status` is not volatile: a poll of the status says the task
 *  is finished before its outputs are there. The listeners are called after that copy, on the same thread, so the latch is the barrier (and its count-down is what makes the
 *  outputs visible to the reader). Must be called before `task.start()`; it is registered first, so no later listener that throws can keep it closed. */
CountDownLatch watchTaskEnd(def task) {
    def ended = new CountDownLatch(1)
    task.listen { event -> if (event.responseType in TASK_END_EVENTS) ended.countDown() }
    return ended
}

/** Wait for a started task whose end is signalled by `ended` (see `watchTaskEnd`). Esc (or the harness) sends Cancel; a tool that ignores it for CANCEL_GRACE_MS is killed
 *  (with every process it started). Returns when Cancel was sent (epoch ms), or null if it never was. When the status reads finished but the outputs are not published within
 *  OUTPUTS_WAIT_MS the wait ends and says so in the log; the caller sees `ended.count > 0`. */
Long waitForTask(Service service, def task, long started, CountDownLatch ended, java.util.concurrent.atomic.AtomicBoolean windowCancel = null) {
    Long cancelSent = null
    Long finishedSeen = null
    IJ.resetEscape()
    def cancelAfter = hooks.cancelAfterMs()
    while (!ended.await(CANCEL_POLL_MS, TimeUnit.MILLISECONDS)) {
        hooks.whileWaiting(System.currentTimeMillis() - started)
        logHeartbeat(started)
        if (task.status.isFinished()) {
            if (finishedSeen == null) finishedSeen = System.currentTimeMillis()
            if (System.currentTimeMillis() - finishedSeen > OUTPUTS_WAIT_MS) {
                lcLog("ERROR", "the task reads " + task.status + " but its outputs were not published " + OUTPUTS_WAIT_MS + " ms later")
                break
            }
            continue
        }
        boolean windowPressed = windowCancel != null && windowCancel.get()     // the Cancel button of the running tool's window: works whatever window has the focus (Esc only with an ImageJ window)
        if (cancelSent == null && (windowPressed || IJ.escapePressed() || hooks.cancelWhen(System.currentTimeMillis() - started) || (cancelAfter != null && System.currentTimeMillis() - started > cancelAfter))) {
            task.cancel()
            cancelSent = System.currentTimeMillis()
            IJ.showStatus("LabConstrictor: cancelling...")
        }
        if (cancelSent != null && System.currentTimeMillis() - cancelSent > CANCEL_GRACE_MS) {
            lib("LCWorkers").killTree(service)               // the tool ignored Cancel: the worker and everything it started
            settleAfterKill(task, ended)
            break
        }
    }
    return cancelSent
}

/** After the worker was killed: the client learns that its worker is dead on a thread of its own, so the task still reads RUNNING for a moment. The outcome (what the person is
 *  told, and the done status of the run: a crash after Cancel is cancelled) must not be read before the task has said it ended. This waits for that condition, not for a
 *  time, for at most KILL_SETTLE_MS; a task that still reads unfinished then is said in the log (its status is then reported as it is). */
void settleAfterKill(def task, CountDownLatch ended) {
    if (!ended.await(KILL_SETTLE_MS, TimeUnit.MILLISECONDS)) lcLog("ERROR", "the task still reads " + task.status + " " + KILL_SETTLE_MS + " ms after its worker was killed: its end was never reported")
}

/** Close the worker and make sure it is gone: no worker is ever left behind. The worker is claimed from the registry first, so that exactly one caller closes it (the run, a
 *  lookup, the shutdown hook); a worker somebody else already closed is left to them. */
/** Close `service` unless another caller already did. Returns how long the worker took to go (seconds), or null when it was closed elsewhere. */
Double closeWorker(Service service) {
    IJ.showProgress(1.0)
    Double seconds = null
    if (!lib("LCWorkers").release(service, { Service closing -> seconds = closeLiveWorker(closing) })) lcLog("INFO", "worker already closed by another caller")
    return seconds
}

/** Close a worker this caller owns: ask it to exit, wait EXIT_WAIT_MS, kill it when it stays. Returns how long it took (seconds). A kill is a WARNING: every run then
 *  waits EXIT_WAIT_MS longer than it needs to (a thread the tool's library left running kept older workers alive; labconstrictor-tools leaves within 3 s since 0.3.0a5). */
double closeLiveWorker(Service service) {
    long closing = System.currentTimeMillis()
    def started = lib("LCWorkers").descendantsOf(service)       // seen now: once the worker has exited, what it started is no longer findable
    boolean killed
    try { service.close(); killed = waitForExit(service, EXIT_WAIT_MS) }
    // groovylint-disable-next-line CatchThrowable
    catch (Throwable problem) {                          // cleanup: broad on purpose, whatever close() throws the worker must still be killed
        lcLog("ERROR", "could not close the worker cleanly: " + problem, problem); lib("LCWorkers").killTree(service); killed = true
    }
    lib("LCWorkers").reap(started)                       // a process the tool started and left running outlives the worker otherwise
    double seconds = (System.currentTimeMillis() - closing) / MS_PER_SECOND
    if (killed) lcLog("WARNING", "the worker did not exit within " + (EXIT_WAIT_MS / MS_PER_SECOND) + " s of being closed and was killed (each run waits that long: a newer labconstrictor-tools in the app leaves within 3 s)")
    return seconds
}

// ---- the small Cancel window of a running tool (from the menu only): Esc stops a tool only while an ImageJ window has the focus, this button always does
@Field final String CANCEL_WINDOW_NAME = "lc-cancel-window"
@Field Map activeCancelWindow = null               // the window of the tool running now, for the progress listener (one tool runs at a time per plugin run)

/** Open a small window that is not modal with the tool's name, its latest progress line and a Cancel button. Pressing Cancel or closing the window asks the tool to stop
 *  (as Esc does). Returns [dialog, pressed (AtomicBoolean), line (JLabel)], or null when no window may open (a macro, no screen, a test harness without it). */
Map openCancelWindow(String toolName) {
    if (!hooks.cancelWindow() || quietRun || java.awt.GraphicsEnvironment.isHeadless()) return null
    def pressed = new java.util.concurrent.atomic.AtomicBoolean(false)
    Map window = [pressed: pressed]
    javax.swing.SwingUtilities.invokeAndWait {
        def dialog = new javax.swing.JDialog((java.awt.Frame) IJ.getInstance(), "LabConstrictor: " + toolName, false)
        dialog.setName(CANCEL_WINDOW_NAME)                  // how a test (or a person's script) tells it from a form, which also has a Cancel button
        def line = new javax.swing.JLabel("Running " + toolName + "...")
        def button = new javax.swing.JButton("Cancel")
        Closure press = {
            if (pressed.getAndSet(true)) return
            button.setEnabled(false); button.setText("Cancelling...")
            line.setText("Cancelling " + toolName + "...")
        }
        button.addActionListener { press() }
        dialog.setDefaultCloseOperation(javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE)
        dialog.addWindowListener(new java.awt.event.WindowAdapter() { void windowClosing(java.awt.event.WindowEvent ignored) { press() } })
        def panel = new javax.swing.JPanel(new java.awt.BorderLayout(12, 8))
        panel.setBorder(javax.swing.BorderFactory.createEmptyBorder(10, 12, 10, 12))
        panel.add(line, java.awt.BorderLayout.CENTER)
        panel.add(button, java.awt.BorderLayout.EAST)
        dialog.setContentPane(panel)
        dialog.pack()
        dialog.setSize(Math.max(dialog.getWidth(), 420), dialog.getHeight())
        dialog.setLocationRelativeTo(IJ.getInstance())
        dialog.setVisible(true)
        window.dialog = dialog; window.line = line
    }
    activeCancelWindow = window
    return window
}

/** Show `message` (a progress line of the tool) in the Cancel window, if there is one and Cancel was not pressed. */
void sayInCancelWindow(String message) {
    Map window = activeCancelWindow
    if (window == null || !message || window.pressed.get()) return
    javax.swing.SwingUtilities.invokeLater { window.line.setText(message) }
}

/** Close the Cancel window (whatever happened to the run). */
void closeCancelWindow(Map window) {
    if (window == null) return
    activeCancelWindow = null
    javax.swing.SwingUtilities.invokeLater { window.dialog.dispose() }
}

/** Run one task through Appose; Esc, the Cancel window (or the harness) requests cancel, a tool that ignores it is killed. */
Map runTool(Map app, Map tool, Map inputs) {
    // groovylint-disable-next-line ExplicitLinkedListInstantiation
    def workerOutput = new LinkedList<String>()              // the worker's stderr tail: tracebacks, import errors, native crashes
    def service = newWorkerService(app, workerOutput)
    lcLog("INFO", "starting worker for " + app.name + " python=" + app.python + " module=" + app.module + " tool=" + tool.id)
    def progress = []
    def task = service.task(TOOL_PREFIX + tool.id, inputs)
    def ended = watchTaskEnd(task)
    listenForProgress(task, progress)
    def started = System.currentTimeMillis()
    Long cancelSent = null
    Double closeSeconds = null
    Map cancelWindow = null
    String running = "LabConstrictor: running " + (tool.label ?: tool.id) + ESC_HINT
    synchronized (progressLog) { progressLog.putAll([lastLogged: 0L, lastMessage: null, lastNews: started, tool: (tool.label ?: tool.id) as String]) }
    try {
        task.start()
        IJ.showStatus(running)
        IJ.log(running + "; progress is written here")
        cancelWindow = openCancelWindow((tool.label ?: tool.id) as String)
        cancelSent = waitForTask(service, task, started, ended, cancelWindow?.pressed as java.util.concurrent.atomic.AtomicBoolean)
    } finally {                                              // also when interrupted or when anything above throws
        closeCancelWindow(cancelWindow)
        closeSeconds = closeWorker(service)
    }
    def published = ended.count == 0                         // the client has finished with the outcome: the outputs are all there
    def unpublished = task.status == Service.TaskStatus.COMPLETE && !published    // the status was set but the outputs never followed: not a success, said as a failure
    def complete = task.status == Service.TaskStatus.COMPLETE && published
    def error = unpublished ? "The tool finished, but its results did not arrive within " + (OUTPUTS_WAIT_MS / MS_PER_SECOND) + " s, so they are not shown. Run it again." : task.error
    if (complete) lcLog("INFO", "task COMPLETE tool=" + tool.id + " timings=" + task.outputs?.timings)
    else lcLog("ERROR", "task " + task.status + " tool=" + tool.id + " error=" + (error ?: "") + (workerOutput ? "\n--- worker output ---\n" + workerOutput.takeRight(LOG_WORKER_LINES).join("\n") : ""))
    return [status: unpublished ? "FAILED" : task.status.toString(), complete: complete, error: error, workerOutput: workerOutput.takeRight(OUTCOME_WORKER_LINES),
            outputs: published ? task.outputs : [:], progress: progress, workerAlive: service.isAlive(), cancelRequested: cancelSent != null, runningStatus: running,
            seconds: (System.currentTimeMillis() - started) / MS_PER_SECOND, workerCloseSeconds: closeSeconds,
            cancelWindow: cancelWindow == null ? null : [shown: true, pressed: cancelWindow.pressed.get()]]
}

/** After close(): wait for the worker to exit on its own, then kill it so no process is ever left behind. Returns whether it had to be killed. */
boolean waitForExit(Service service, int timeoutMs) {
    def deadline = System.currentTimeMillis() + timeoutMs
    while (service.isAlive() && System.currentTimeMillis() < deadline) Thread.sleep(EXIT_POLL_MS)
    if (!service.isAlive()) return false
    lib("LCWorkers").killTree(service)
    return true
}

// ---- what became of a run: failure text, run record
/** One line saying the likely cause of a worker that died (same wording as labconstrictor_tools.log.hint_for_exit). */
String crashHint(Map outcome) {
    if (outcome.cancelRequested) return "The tool did not stop when Cancel was pressed, so its worker was stopped."
    def exit = (outcome.error =~ /exit code (-?\d+)/).with { it.find() ? it.group(1) as Long : null }
    def text = (outcome.error ?: "") + "\n" + (outcome.workerOutput ?: []).join("\n")
    if (text.contains("ModuleNotFoundError") || text.contains("ImportError"))
        return "A Python package is missing or broken in the app's environment (see the traceback below)."
    if (exit in EXIT_KILLED) return "The worker was killed (out of memory? the OS OOM killer ends big image jobs this way)."
    if (exit in EXIT_SEGFAULT) return "The worker crashed natively (segmentation fault in a compiled library)."
    // code 3 alone is not proof of an import failure: the Windows C runtime ends a process with 3 for abort() too, so the worker's own words are required
    if (exit == EXIT_IMPORT_FAILED && text.contains(IMPORT_FAILED_MARKER)) return "The app's tool module failed to import (see the traceback below)."
    return "The worker process stopped unexpectedly."
}

/** The worker's own last lines without the protocol chatter ("[SERVICE-n] {...}", raw JSON lines, which the log has): what a person or a run record should read. */
List<String> workerLines(Map outcome) {
    return (outcome.workerOutput ?: []).findAll { !(it =~ /^\[SERVICE-\d+\]/) && !it.trim().startsWith("{") } as List<String>
}

/** Text of the error dialog for a failed or crashed run: what happened, the worker's own output, where the details are. */
String failureMessage(Map outcome, Map summary) {
    // protocol chatter ("[SERVICE-n] {...}", raw JSON lines) is in the log, not for people; a long line would make the dialog wider than the screen
    def worker = workerLines(outcome)
            .collect { it.length() > DIALOG_LINE_CHARS ? it.substring(0, DIALOG_LINE_CHARS) + " …" : it }
    return (outcome.status == "CRASHED" ? crashHint(outcome) + "\n\n" : "") + (outcome.error ?: "failed") +
           (worker ? "\n\nWorker output (last lines):\n" + worker.takeRight(DIALOG_WORKER_LINES).join("\n") : "") +
           "\n\nRun record: " + (summary.run_record ?: "(none)") + "\nLog file: " + new File(lcHome(), "logs/labconstrictor.log").path
}

/** The state of a run's owned folders: the run record folder (made when the worker starts, owner marker first) and, only when a file has to be kept, the results folder. */
Map newRetentionState(Map app, Map tool, Map summary) {
    Map state = [record: null, kept: [:], identity: [run_id: UUID.randomUUID().toString(), started_utc: lib("LCRetention").nowUtc()]]
    try {
        state.record = lib("LCRetention").makeRunFolder(new File(lcHome()), app.name as String, tool.id as String)
        summary.run_record = (state.record as File).path
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {                     // a record must never break a run, but its absence must be visible
        lcLog("WARNING", "could not make the run record folder: " + problem, problem)
        IJ.log("LabConstrictor: the run record folder could not be made (" + problem.message + "); this run will have no record")
        summary.run_record_error = problem.toString()
    }
    return state
}

/** The outcome of a run that the host itself could not carry out (an exception before or after the worker): recorded as failed, with the exception as the error. */
Map hostFailureOutcome(Throwable problem) {
    return [status: "FAILED", complete: false, error: "LabConstrictor (Fiji) failed: " + problem, workerOutput: [], outputs: [:], progress: [], cancelRequested: false, seconds: 0.0d]
}

/** Complete the owned folders of a finished run: run.json (content and status from the Tools helpers), `.lc-done.json` in the run record folder and in the results
 *  folder if there is one (last, 3.2), then the prune subprocess (3.1.3). Never throws: a problem is said in the Log and the folders then stay unfinished, which
 *  means they are never removed (a half-written folder is never eligible). Returns the path of the run record folder, or null. */
String finishRetention(Map inputs, Map outcome, Map run, Map summary) {
    Map app = run.app, tool = run.tool
    File record = run.kept.record as File, results = run.kept.folder as File
    if (record == null && results == null) return null
    try {
        Map<String, Object> reported = (run.kept.paths ?: [:]) as Map<String, Object>
        Map<String, Object> request = [app: app.name, tool: tool.id, inputs: inputs, seconds: outcome.seconds, stderr: workerLines(outcome).join("\n"),
                                       run_id: run.kept.identity.run_id, started_utc: run.kept.identity.started_utc, finished_utc: lib("LCRetention").nowUtc(),
                                       task: [status: outcome.status, error: outcome.error, code: null, traceback: null, outputs: outcome.outputs ?: [:], cancel_requested: outcome.cancelRequested],
                                       extra: [host: "fiji", log_file: new File(lcHome(), "logs/labconstrictor.log").path, reported_paths: reported]]
        Map<String, Object> made = lib("LCRunRecord").compose(app, request, lcHome(), SCRUBBED_ENV)
        if (record != null) new File(record, "run.json").setText(made.record as String, "UTF-8")
        [record, results].findAll { it != null }.each { File folder -> lib("LCRetention").writeDone(folder, made.status as String) }
        summary.done_status = made.status
        startPrune(app, summary)
        return record?.path
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {                       // the folders stay as they are (no done marker): nothing is removed, and the person is told
        lcLog("ERROR", "could not complete the run record: " + problem, problem)
        IJ.log("LabConstrictor: the run record could not be completed (" + problem.message + "); the folder stays unfinished and is not cleaned up: " + (record ?: results))
        summary.run_record_error = problem.toString()
        return record?.path
    }
}

/** After the done markers: start the Tools prune in a subprocess and go on (3.1.3). It is not waited for, its exit code is ignored and a failure goes to the log;
 *  a Tools without the command starts nothing, says so, and nothing is deleted by the host instead (compatibility rule 6). */
void startPrune(Map app, Map summary) {
    String unavailable = lib("LCRetention").pruneUnavailable(app.schema as Map)
    if (unavailable != null) {
        lcLog("WARNING", unavailable)
        IJ.log("LabConstrictor: " + unavailable)
        summary.prune = [started: false, reason: unavailable]
        return
    }
    List<String> command = hooks.pruneCommand(lib("LCRetention").pruneCommand(app)) as List<String>
    Map<String, String> environment = [PYTHONPATH: app.runtime_path, PYTHONNOUSERSITE: "1", PYTHONSAFEPATH: "1", PYTHONIOENCODING: "utf-8", LC_HOME: lcHome()]
    Thread watcher = lib("LCRetention").startPrune(command, environment, new File(System.getProperty("user.dir")), { String level, String message, Throwable problem -> lcLog(level, message, problem) })
    summary.prune = [started: watcher != null, command: command, environment: environment]
    if (watcher != null && hooks.awaitPrune()) watcher.join()
}

/** Run the tool, then keep the command and show the outcome; the run's owned folders are completed whatever happens (see finishRetention).
 *  The message that tells the person (a message result, an error, "nothing found") is shown after the folders are complete: a modal dialog waits for a click, and the
 *  run record must not wait with it (issue #57: the folder held only `.lc-owner.json` while the dialog was open, and `finished_utc` was the time of the click).
 *  From a macro there is no dialog at all (tellPerson). */
void runAndShow(Map app, Map tool, Map inputs, Map run, Map summary) {
    Map outcome = null
    Closure tell = null
    try {
        outcome = runTool(app, tool, inputs)
        summary << [request: inputs, status: outcome.status, error: outcome.error, progress_events: outcome.progress,
                    worker_alive_after: outcome.workerAlive, cancel_requested: outcome.cancelRequested, running_status: outcome.runningStatus,
                    worker_close_s: outcome.workerCloseSeconds, cancel_window: outcome.cancelWindow]
        summary.timings.worker_run_s = outcome.seconds
        rememberCommand(app, tool, inputs, run.images, summary)
        tell = reportOutcome(app, outcome, run, summary)
    // groovylint-disable-next-line CatchThrowable
    } catch (Throwable problem) {                         // whatever stops the run: the record says so, then the problem goes on to the entry point
        outcome = outcome ?: hostFailureOutcome(problem)
        throw problem
    } finally {
        finishRetention(inputs, outcome ?: hostFailureOutcome(new IllegalStateException("the run did not report an outcome")), run, summary)
    }
    if (tell != null) {
        hooks.beforeMessage(summary)
        tell()
    }
}

// ---- the coordinate frame (docs/SPEC_WRONG_SCIENCE.md section 1)
/** A result coordinate `x` (the centre of pixel i at integer i) as the ImageJ coordinate of the source: c = x0 + (x + 0.5) * downsample (1.1.3). ImageJ's
 *  pixel i spans [i, i+1), so Fiji draws ROI vertices at c itself; with the offset 0 and the downsample 1 that is the `x + 0.5` of every earlier version. */
double placed(double x, double offset, double downsample) { return offset + (x + PIXEL_CENTRE) * downsample }

/** `x` of a result in the ImageJ coordinates of the image `frame` describes. */
double placedX(double x, Map frame) { return placed(x, frame.axes_offset.x as double, frame.downsample as double) }

/** `y` of a result in the ImageJ coordinates of the image `frame` describes. */
double placedY(double y, Map frame) { return placed(y, frame.axes_offset.y as double, frame.downsample as double) }

/** The frame the run records at the click for one exported image (1.1.2): the source (the ImagePlus object, or the file), the exported width x height,
 *  `axes_offset` (the origin of the exported area in the full-resolution image: 0, Fiji writes the whole image), the exported `plane` (channel, z, t, one-based as
 *  ImageJ counts them; channel 0 when every channel was exported, z and t of the window at the click) and `downsample` (1). There is no `transform`: ImageJ
 *  images have none, so the mapping back is the identity by construction (1.3). `window` is the window a file's results go to, opened when one is needed. */
Map frameOf(String name, def source, def modifiers) {
    def frame = [name: name, downsample: FRAME_DOWNSAMPLE, axes_offset: [t: 0, z: 0, y: 0.0d, x: 0.0d], image: null, file: null, window: null]
    def plane = [c: modifiers?.channel ?: 0, z: 1, t: 1]
    if (source instanceof ImagePlus) {
        plane.z = source.getSlice(); plane.t = source.getFrame()
        return frame + [image: source, label: source.getTitle(), width: source.getWidth(), height: source.getHeight(), plane: plane]
    }
    def file = new File(source as String), header = LCCalibration.header(file)
    return frame + [file: file.path, label: file.name, width: header?.width ?: 0, height: header?.height ?: 0, plane: plane, header: header]
}

/** What the harness and the log may say about the frames of a run (no windows or calibrations: plain values). */
Map describeFrames(Map frames) {
    return frames.collectEntries { name, f -> [(name): [label: f.label, width: f.width, height: f.height, plane: f.plane, axes_offset: f.axes_offset, downsample: f.downsample, file: f.file != null]] }
}

/** The window a file input's results are drawn on: the file opened in its own window, titled with its name (1.3), once per run. Null when Fiji cannot open it
 *  (the result is then a table and a file). It is never looked for among the open windows: an open image is another frame. */
ImagePlus fileWindow(Map frame) {
    if (frame.window != null) return frame.window as ImagePlus
    def window = openForChannel(new File(frame.file as String))
    if (window == null) return null
    window.show()
    frame.window = window
    return window
}

/** The source a points or outlines result belongs to: the input `apply_to` names, else the first image (or labels) input the tool declares (PROTOCOL.md). */
String sourceNameOf(Map r, Map run) {
    if (r.apply_to) return r.apply_to as String
    return (run.tool?.inputs ?: []).find { it.type in ["image", "labels"] }?.name
}

/** Where a points or outlines result goes: [frame, image] (the source's own ImagePlus by object, or the window its file was opened in), or [reason] saying why
 *  there is no image to place it on. Never the current image, never the image an earlier output showed (1.1.5, 1.1.6). */
Map placementOf(Map r, Map run) {
    def name = sourceNameOf(r, run)
    if (name == null) return [reason: "the tool has no image input to place them on"]
    def frame = run.frames[name]
    if (frame == null) return [reason: "'" + name + "' was not an image given to the tool"]
    if (frame.image != null) return [frame: frame, image: frame.image]
    def window = fileWindow(frame)
    if (window == null) return [reason: "the image '" + frame.label + "' was given as a file that Fiji cannot open"]
    return [frame: frame, image: window]
}

/** Put `roi` on the exported plane of `image` (1.1.9, 1.3): a result with no t / z lands on the plane that was exported, never on plane 0. A single image has no planes. */
void placeOnPlane(ij.gui.Roi roi, ImagePlus image, Map plane) {
    if (image.getStackSize() <= 1) return
    if (image.isHyperStack()) { roi.setPosition(plane.c as int, plane.z as int, plane.t as int); return }
    int channel = (plane.c as int) > 0 ? plane.c as int : (image.getNChannels() > 1 ? 0 : 1)     // a stack of channels only is not a "hyperstack" to ImageJ: it is placed by stack index
    if (channel > 0) roi.setPosition(image.getStackIndex(channel, plane.z as int, plane.t as int))     // channel 0: every channel was exported, the ROI belongs to all of them
}

/** Said once when results without t / z land on the exported plane of a stack. */
void sayPlane(String name, ImagePlus image, Map plane) {
    if (image.getStackSize() <= 1) return
    def sentence = "'" + name + "': placed on the exported plane (channel " + (plane.c ?: "all") + ", z " + plane.z + ", t " + plane.t + ") of '" + image.getTitle() + "'"
    IJ.log("LabConstrictor: " + sentence)
    lcLog("INFO", sentence)
}

/** Why a result that names planes (a `t` or `z` column or property) cannot be placed on `image`, or null. Placing results on the planes of a stack is not done
 *  yet: such a result is never put on one plane as if it had none (a table or a file is shown instead). */
String planeProblem(boolean namesPlanes, ImagePlus image) {
    return namesPlanes && image.getStackSize() > 1 ? "it has t / z planes and this version places results on the exported plane only" : null
}

/** The results folder of this run under <home>/results, made on first use and owned (owner marker first, done marker when the run ends): a result file the host could
 *  not draw, or a FileOut written inside the job folder (which is removed), is moved here and this path is what the person is told (3.4). Older ones are cleaned
 *  up by the Tools prune like every owned folder past the quota; the host never deletes them. */
File keptFolder(Map run) {
    if (!run.kept.folder) run.kept.folder = lib("LCRetention").makeResultFolder(new File(lcHome()), run.app.name as String, (run.tool?.id ?: "tool") as String)
    return run.kept.folder as File
}

/** Keep a result file the host could not draw: copied (the job folder is removed) into this run's results folder, never over a file already there. Returns the new
 *  path, which the run record also lists under `reported_paths`. */
String keepResultFile(Map run, String path, String resultName = null) {
    File source = new File(path), folder = keptFolder(run)
    File target = new File(folder, source.name)
    for (int n = 1; target.exists(); n++) target = new File(folder, n + "_" + source.name)
    Files.copy(source.toPath(), target.toPath())
    if (resultName != null) run.kept.paths = (run.kept.paths ?: [:]) + [(resultName): target.path]
    return target.path
}

/** Whether `path` is inside the job folder of the run (the folder that is removed when the run ends). */
boolean insideJobFolder(Map run, String path) {
    return run.jobDir != null && new File(path).canonicalFile.toPath().startsWith((run.jobDir as File).canonicalFile.toPath())
}

/** The sentence for an image or labels result whose size is not the exported size of its source (1.1.7); the one in conformance.json messages.size_mismatch. */
String sizeMismatchText(String name, List<Integer> size, String source, List<Integer> exported) {
    return String.format(Locale.ROOT, SIZE_MISMATCH_TEXT, name, size[0], size[1], source, exported[0], exported[1])
}

/** Carry the spatial calibration of the source (pixel size, units, origin; not its gray-value calibration) onto the result image: the result lies in the same pixel frame. */
void carryCalibration(ImagePlus result, ij.measure.Calibration from) {
    def to = result.getCalibration()
    to.pixelWidth = from.pixelWidth; to.pixelHeight = from.pixelHeight; to.pixelDepth = from.pixelDepth
    to.xOrigin = from.xOrigin; to.yOrigin = from.yOrigin; to.zOrigin = from.zOrigin
    to.setXUnit(from.getXUnit()); to.setYUnit(from.getYUnit()); to.setZUnit(from.getZUnit())
    result.setCalibration(to)
}

/** The calibration an image or labels result takes: that of the source its output declares with ApplyTo (the open image by object, read now, so a result follows
 *  its image; a file by its header), when the sizes match. Another size, or no source, leaves the result at the pixel origin with no calibration, and the size mismatch
 *  is said (1.1.6, 1.1.7). Returns the sentence to show, or null. */
String placeImage(ImagePlus result, Map r, Map run) {
    def declared = (run.tool?.outputs ?: []).find { it.name == r.name }?.display?.apply_to
    def name = r.apply_to ?: declared
    def frame = name ? run.frames[name] : null
    if (frame == null) return null
    def calibration = frame.image != null ? frame.image.getCalibration() : frame.header?.calibration
    if (frame.width > 0 && (result.getWidth() != frame.width || result.getHeight() != frame.height))
        return sizeMismatchText(r.name as String, [result.getWidth(), result.getHeight()], frame.label as String, [frame.width as int, frame.height as int])
    if (calibration != null) carryCalibration(result, calibration as ij.measure.Calibration)
    return null
}

// ---- showing results (switch on result type only)
/** Show every result by its type; one that cannot be shown is reported and does not hide the others. `run` is [app, tool, images, frames, kept]: the run the results
 *  belong to (its frames are what they are placed by). Returns the summary entries for the harness. */
Map showResults(Map app, List results, Map run) {
    def summary = [:]
    def replaced = (run.tool?.outputs ?: []).findAll { it.replace }.collect { it.name } as Set
    results.each { r ->
        try {
            switch (r.type) {
                case ["image", "labels"]: showImage(app, r, run, summary, r.name in replaced); break
                case "table": showTable(r, summary, r.name in replaced); break
                case "values": showValues(app, r, summary); break
                case "message": showMessage(app, r, run, summary); break
                case "points": showPoints(app, r, run, summary, r.name in replaced); break
                case "shapes": showShapes(app, r, run, summary, r.name in replaced); break
                case "file": showFile(r, run, summary); break
                case "affine": showAffine(r, run.images, results, summary, r.name in replaced); break
                default: throw new IllegalStateException("the tool returned a result of the type '" + r.type + "', which this version of Fiji LabConstrictor cannot show")
            }
        // groovylint-disable-next-line CatchException
        } catch (Exception problem) {          // broad on purpose: one result that cannot be shown must not hide the others
            def text = "could not show the result '" + r.name + "': " + problem.message + keepUnshown(run, r, summary)
            lcLog("ERROR", text, problem)
            IJ.log("LabConstrictor: " + text)
            summary.display_errors = (summary.display_errors ?: []) + [text]
        }
    }
    return summary
}

/** A result that could not be shown still has its file in the job folder, which is removed when the run ends: it is moved to the owned results folder and the sentence says
 *  where it is (RET-14). Returns the text to add to the message ("" when there is no file or it is outside the job folder). A move that fails is said, never hidden. */
String keepUnshown(Map run, Map r, Map summary) {
    if (!(r.path instanceof String) || !new File(r.path as String).isFile() || !insideJobFolder(run, r.path as String)) return ""
    try {
        String kept = keepResultFile(run, r.path as String, r.name as String)
        summary["kept_" + r.name] = kept
        return "; the file is kept at " + kept
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {
        lcLog("ERROR", "could not keep the file of the result '" + r.name + "': " + problem, problem)
        return "; the file could NOT be kept (" + problem.message + ") and goes with the temporary folder"
    }
}

/** A file result: a file the tool wrote inside the job folder is moved to the owned results folder and that path is reported, never the path of a folder about to be
 *  removed (RET-10); a file anywhere else is reported where it is and never moved or changed. */
void showFile(Map r, Map run, Map summary) {
    if (!new File(r.path as String).isFile()) throw new IllegalStateException("the tool reported the file " + r.path + " but it does not exist")
    String shown = insideJobFolder(run, r.path as String) ? keepResultFile(run, r.path as String, r.name as String) : r.path as String
    IJ.log("Output file: " + shown)
    lcLog("INFO", "output file " + r.name + ": " + shown)
    summary["file_" + r.name] = shown
}

/** One value of a `values` result as text. JSON cannot hold NaN or Infinity, so the worker sends them as null: the protocol says a host reads that as "not a finite number". */
String valueText(def value) {
    if (value == null) return NOT_FINITE_TEXT
    return value instanceof List ? "[" + value.collect { valueText(it) }.join(", ") + "]" : value.toString()
}

/** A values result: `name=value` pairs in the Log (and in the log file, for support). */
void showValues(Map app, Map r, Map summary) {
    def text = r.values.collect { key, value -> key + "=" + valueText(value) }.join(", ")
    IJ.log(app.display_name + " " + r.name + ": " + text)
    lcLog("INFO", "result values " + r.name + ": " + text)
    summary["values_" + r.name] = r.values
}

/** An image / labels result: opened as a new window `<app>:<name>` (numbered when the title is taken; replace=true closes the previous one first). An output that
 *  declares ApplyTo takes the calibration of its source when the sizes match, else it stays at the pixel origin and the size mismatch is said once (1.1.7). The
 *  place is always recomputed from this result and its source: the window it replaces is gone, so nothing of it is kept (1.1.8). */
void showImage(Map app, Map r, Map run, Map summary, boolean replace = false) {
    def imp = openForChannel(new File(r.path as String))   // ImageJ's own "cannot open" dialog goes to the Log (a modal dialog would block the run)
    if (imp == null) throw new IllegalStateException("Fiji cannot open the result image (the reason is in the Log window)")
    def title = app.name + ":" + r.name
    if (replace) {                                           // Replace(): the previous result of this output makes way (no "name [1]" pile)
        def previous = WindowManager.getImage(title)
        if (previous != null) { previous.changes = false; previous.close() }
    }
    for (int n = 1; WindowManager.getImage(title) != null; n++) title = app.name + ":" + r.name + " [" + n + "]"   // a chain must be able to tell results apart
    imp.setTitle(title)
    def mismatch = placeImage(imp, r, run)
    if (mismatch) {
        IJ.log("LabConstrictor: " + mismatch)
        lcLog("WARNING", mismatch)
        summary["size_mismatch_" + r.name] = mismatch
    }
    imp.show()
    summary["image_" + r.name] = [imp.getWidth(), imp.getHeight(), imp.getStackSize(), imp.getBitDepth()]   // every plane, channels included
    summary["dims_" + r.name] = [frames: imp.getNFrames(), slices: imp.getNSlices(), channels: imp.getNChannels()]   // as Fiji shows it: a hyperstack's T, Z, C
    summary["calibration_" + r.name] = [width: imp.getCalibration().pixelWidth, height: imp.getCalibration().pixelHeight, unit: imp.getCalibration().getUnit(),
                                        x_origin: imp.getCalibration().xOrigin, y_origin: imp.getCalibration().yOrigin]
}

/** A message result: in the log now, and kept in `run.messages` for the dialog that reportOutcome has shown once the run record is complete (only when a person
 *  is running the tool from the menu: see tellPerson). Markdown emphasis is removed: a dialog shows plain text. */
void showMessage(Map app, Map r, Map run, Map summary) {
    def text = (r.text as String).replaceAll(/\*\*(.+?)\*\*/, '$1').replaceAll(/(?m)^\s*[-*] /, "\u2022 ")
    IJ.log(app.display_name + ": " + text)
    summary["message_" + r.name] = r.text
    run.messages = ((run.messages ?: []) as List) + [text]
}

/** Why a points or outlines result is not drawn: the files are kept (the job folder is removed) and the sentence says where. Returns the kept path. */
String keepUndrawn(Map run, Map r, String what, String reason) {
    def kept = keepResultFile(run, r.path as String, r.name as String)
    def sentence = "'" + r.name + "': " + what + " not placed on an image: " + reason + ". The file is " + kept
    lcLog("INFO", sentence)
    IJ.log("LabConstrictor: " + sentence)
    return kept
}

/** Points (columns y, x in pixels of the image named by apply_to, else of the first image input): a multi-point ROI on that image at c = x0 + (x + 0.5) * downsample,
 *  on the exported plane of a stack, also kept in the ROI Manager under the output's name, and a table with the properties. With no image to place them on (no
 *  image input, or a file Fiji cannot open) they are a table and the file is kept: never on another image. */
void showPoints(Map app, Map r, Map run, Map summary, boolean replace) {
    def table = ResultsTable.open(r.path)
    def placement = placementOf(r, run)
    def reason = placement.reason ?: planeProblem(PLANE_KEYS.any { table.getColumnIndex(it) != ResultsTable.COLUMN_NOT_FOUND }, placement.image as ImagePlus)
    if (reason) {                                            // nothing to place them on: the table is still the result
        showTableWindow(table, app.name + ":" + r.name, replace)
        def kept = keepUndrawn(run, r, table.size() + " point(s)", reason + ": shown as a table")
        summary["points_" + r.name] = [count: table.size(), image: null, columns: table.getHeadings() as List]
        summary["undrawn_" + r.name] = [reason: reason, kept: kept]
        return
    }
    def target = placement.image as ImagePlus, frame = placement.frame as Map
    def roi = pointRoiOf(table, frame)
    roi.setName(app.name + ":" + r.name)
    placeOnPlane(roi, target, frame.plane as Map)
    def manager = ij.plugin.frame.RoiManager.getRoiManager()
    if (replace) {                                           // Replace(): the previous points of this output make way
        def indexes = (0..<manager.getCount()).findAll { manager.getRoi(it).getName() == roi.getName() } as int[]
        if (indexes) manager.setSelectedIndexes(indexes).with { manager.runCommand("Delete") }
    }
    target.setRoi(roi)
    manager.addRoi(roi)
    showTableWindow(table, app.name + ":" + r.name, replace)
    sayPlane(r.name as String, target, frame.plane as Map)
    summary["points_" + r.name] = [count: table.size(), image: target.getTitle(), columns: table.getHeadings() as List]
    summary["placed_" + r.name] = [source: frame.label, file: frame.file != null, plane: frame.plane]
}

/** The multi-point ROI of a points table in the ImageJ coordinates of the image `frame` describes: every point at c (1.1.3). */
ij.gui.PointRoi pointRoiOf(ResultsTable table, Map frame) {
    def xs = new float[table.size()], ys = new float[table.size()]
    for (int i = 0; i < table.size(); i++) { xs[i] = (float) placedX(table.getValue("x", i), frame); ys[i] = (float) placedY(table.getValue("y", i), frame) }
    return new ij.gui.PointRoi(xs, ys, xs.length)
}

/** One polygon (rings of [x, y], pixel centres at integers; the first ring is the outline, the others holes) as a ShapeRoi in the ImageJ coordinates of the image
 *  `frame` describes: every vertex at c = x0 + (x + 0.5) * downsample (1.1.3). */
ij.gui.ShapeRoi polygonRoi(List part, Map frame) {
    def path = new java.awt.geom.Path2D.Double(java.awt.geom.Path2D.WIND_EVEN_ODD)
    part.each { ring ->
        ring.eachWithIndex { point, i ->
            double x = placedX(point[0] as double, frame), y = placedY(point[1] as double, frame)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.closePath()
    }
    return new ij.gui.ShapeRoi(path)
}

/** The ROIs of a GeoJSON feature collection (every polygon of the first `limit` features, named `prefix label[.n]`), the polygons and features it had
 *  in all and how many polygons have holes. The cap counts features, the author's objects, like the other hosts. */
Map outlinesOf(def collection, String prefix, int limit, Map frame) {
    def rois = [], holes = 0, polygons = 0
    collection.features.eachWithIndex { feature, index ->
        def geometry = feature.geometry
        def parts = geometry.type == "Polygon" ? [geometry.coordinates] : geometry.coordinates
        polygons += parts.size()
        if (index >= limit || frame == null) return       // no frame: only counted (the outlines are not drawn)
        parts.each { part ->
            if (part.size() > 1) holes++
            def roi = polygonRoi(part, frame)
            def label = feature.properties?.label
            roi.setName(prefix + " " + (label != null ? label : rois.size() + 1) + (parts.size() > 1 ? "." + (rois.size() + 1) : ""))
            rois << roi
        }
    }
    return [rois: rois, holes: holes, total: polygons, features: collection.features.size()]
}

/** Replace(): remove the earlier outlines of this output (named `prefix ...`) from the overlay and the ROI Manager. */
void removeEarlierOutlines(def overlay, def manager, String prefix) {
    for (int i = overlay.size() - 1; i >= 0; i--) if (overlay.get(i).getName()?.startsWith(prefix + " ")) overlay.remove(i)
    def indexes = (0..<manager.getCount()).findAll { manager.getRoi(it).getName()?.startsWith(prefix + " ") } as int[]
    if (indexes) manager.setSelectedIndexes(indexes).with { manager.runCommand("Delete") }
}

/** Outlines (GeoJSON Polygon / MultiPolygon, [x, y] with pixel centres at integers) in the frame of the image named by apply_to (else of the first image input): an
 *  overlay on that image, every vertex at c = x0 + (x + 0.5) * downsample, with holes kept (composite ROIs) and on the exported plane of a stack, and the first
 *  MAX_MANAGER_SHAPES also in the ROI Manager. Replace() swaps this output's previous outlines. With no image to place them on (no image input, a file Fiji
 *  cannot open) the file is kept and said; they are never put on another image. */
void showShapes(Map app, Map r, Map run, Map summary, boolean replace) {
    def collection = new JsonSlurper().parse(new File(r.path as String), "UTF-8")
    def placement = placementOf(r, run)
    def prefix = app.name + ":" + r.name
    def limit = hooks.maxShapes() ?: MAX_SHAPES
    def planes = collection.features.any { feature -> PLANE_KEYS.any { feature.properties?.containsKey(it) } }
    def reason = placement.reason ?: planeProblem(planes, placement.image as ImagePlus)
    def outlines = outlinesOf(collection, prefix, limit, reason ? null : placement.frame as Map)
    def rois = outlines.rois, holes = outlines.holes, total = outlines.total
    if (reason) {
        def kept = keepUndrawn(run, r, total + " outline(s)", reason + ": listed as a file")
        summary["shapes_" + r.name] = [count: total, shown: 0, image: null]
        summary["undrawn_" + r.name] = [reason: reason, kept: kept]
        return
    }
    def target = placement.image as ImagePlus, frame = placement.frame as Map
    def overlay = target.getOverlay() ?: new ij.gui.Overlay()
    def manager = ij.plugin.frame.RoiManager.getRoiManager()
    if (replace) removeEarlierOutlines(overlay, manager, prefix)
    rois.each { placeOnPlane(it, target, frame.plane as Map); overlay.add(it) }
    target.setOverlay(overlay)
    overlay.setStrokeColor(java.awt.Color.YELLOW)
    target.updateAndDraw()
    rois.take(MAX_MANAGER_SHAPES).each { manager.addRoi(it.clone() as ij.gui.Roi) }
    sayPlane(r.name as String, target, frame.plane as Map)
    if (outlines.features > limit) {
        def sentence = "'" + r.name + "': showing the first " + limit + " of " + outlines.features + " outlines"
        IJ.log("LabConstrictor: " + sentence)
        lcLog("INFO", "shapes " + sentence)
    }
    if (rois.size() > MAX_MANAGER_SHAPES) IJ.log("LabConstrictor: '" + r.name + "': the ROI Manager lists the first " + MAX_MANAGER_SHAPES + " of " + rois.size() + " outlines (all are in the overlay)")
    if (holes) IJ.log("LabConstrictor: '" + r.name + "': " + holes + " outline(s) have holes (kept in the overlay and the ROI Manager)")
    summary["shapes_" + r.name] = [count: total, shown: rois.size(), holes: holes, image: target.getTitle(), overlay_size: overlay.size(), manager_count: manager.getCount(),
                                   features: outlines.features]
    summary["placed_" + r.name] = [source: frame.label, file: frame.file != null, plane: frame.plane]
}

/** Show `table` in a results window called `title`. ImageJ would overwrite an open window of that name, so a table that does not replace its
 *  previous result gets a new window `title [n]` (the manifest: add, unless the output declares Replace). Returns the title shown. */
String showTableWindow(ResultsTable table, String title, boolean replace) {
    def shown = title
    if (!replace) for (int n = 1; WindowManager.getFrame(shown) != null; n++) shown = title + " [" + n + "]"
    table.show(shown)
    return shown
}

/** A table result: opened as a results window named after the output (`name [n]` when that one is open, unless the output replaces its previous result). */
void showTable(Map r, Map summary, boolean replace) {
    def table = ResultsTable.open(r.path)
    def title = showTableWindow(table, r.name as String, replace)
    summary["table_" + r.name] = [rows: table.size(), cols: table.getHeadings() as List, first: table.getRowAsString(0), title: title]
}

/** An input image of the run: the image itself, or the file it was given as (opened only when a result needs it). */
ImagePlus asImage(def image) {
    if (image instanceof ImagePlus) return image
    def imp = IJ.openImage(image as String)
    if (imp == null) throw new IllegalStateException("Fiji cannot open " + image)
    return imp
}

/** Optional diagnostic of showAffine: compare Fiji's own warp with an image result of the same run, but only one that is explicitly the warp of this affine (an image result with the
 *  same `apply_to`) and has the same size. Anything else is said in the log and left out of the summary; a failure here is reported on its own and never hides the overlay. */
void crossCheckWarp(Map r, List results, FloatProcessor warped, Map summary) {
    def candidates = results.findAll { it.type == "image" && it.apply_to != null && it.apply_to == r.apply_to }
    if (candidates.isEmpty()) { lcLog("INFO", "affine '" + r.name + "': no image result is declared as its warp (same apply_to), so Fiji's warp is not cross-checked"); return }
    try {
        def other = IJ.openImage(candidates[0].path)
        if (other == null) throw new IOException("cannot open " + candidates[0].path)
        def reference = other.getProcessor().convertToFloat()
        if (reference.getWidth() != warped.getWidth() || reference.getHeight() != warped.getHeight())
            throw new IllegalStateException("its size " + reference.getWidth() + "x" + reference.getHeight() + " is not the warp's " + warped.getWidth() + "x" + warped.getHeight())
        summary.fiji_warp_vs_worker_warp_rel_diff = relativeDifference(warped, reference)
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {                              // a diagnostic only: said (log and summary), never thrown
        lcLog("WARNING", "affine '" + r.name + "': the cross-check with the image result failed: " + problem.message)
        summary.warp_cross_check_skipped = problem.message
    }
}

/** Resample `apply_to` into the `relative_to` frame with the returned matrix (maps source px -> target px) and show a green/magenta overlay. */
void showAffine(Map r, Map images, List results, Map summary, boolean replace = false) {
    def source = asImage(images[r.apply_to]), target = asImage(images[r.relative_to ?: r.apply_to])
    def found = determinantOf(r.matrix_yx)
    if (found.singular) {
        def warning = "the alignment matrix is singular (determinant " + found.det + "): the image collapses onto a line or a point"
        lcLog("WARNING", warning)
        IJ.log("LabConstrictor: " + warning)
        summary.affine_warning = warning
    }
    def warped = resample(source, target.getWidth(), target.getHeight(), r.matrix_yx)
    summary.affine_matrix = r.matrix_yx
    crossCheckWarp(r, results, warped, summary)               // optional diagnostic: never allowed to stop the overlay below
    def gray = { ImagePlus imp -> imp.getProcessor().convertToByteProcessor(true) }
    def green = gray(target), magenta = gray(new ImagePlus("warped", warped))
    def rgb = new ColorProcessor(target.getWidth(), target.getHeight())
    for (int i = 0; i < target.getWidth() * target.getHeight(); i++) {
        int g = green.get(i) & 0xff, m = magenta.get(i) & 0xff
        rgb.set(i, (m << 16) | (g << 8) | m)                  // aligned structures turn white
    }
    def overlayTitle = "Alignment overlay (green = " + (r.relative_to ?: "") + ", magenta = " + r.apply_to + ")"
    if (replace) {                                           // Replace(): the previous overlay of this alignment makes way
        def previous = WindowManager.getImage(overlayTitle)
        if (previous != null) { previous.changes = false; previous.close() }
    }
    def overlay = new ImagePlus(overlayTitle, rgb)
    overlay.show()
    summary.overlay_title = overlay.getTitle()
}

/** The determinant of the 2x3 matrix [[a, b, ty], [c, d, tx]], and whether it is too small (relative) for the matrix to be inverted. */
Map determinantOf(List matrix) {
    def (a, b) = matrix[0]
    def (c, d) = matrix[1]
    double det = a * d - b * c
    return [det: det, singular: !(Math.abs(det) > SINGULAR_TOLERANCE * Math.max(1.0d, Math.abs(a * d) + Math.abs(b * c)))]
}

/** `source` mapped through the 2x3 matrix [[a, b, ty], [c, d, tx]] (source px -> target px) onto a width x height plane. Refuses non-finite
 *  matrices; a singular one (it collapses the image onto a line or a point) is still applied, forwards: each source pixel lands on its target pixel. */
FloatProcessor resample(ImagePlus source, int width, int height, List matrix) {
    def (a, b, ty) = matrix[0]
    def (c, d, tx) = matrix[1]
    if (!matrix.flatten().every { it instanceof Number && Double.isFinite(it as double) })
        throw new IllegalStateException("the alignment matrix contains values that are not finite numbers")
    def input = source.getProcessor().convertToFloat()
    def output = new FloatProcessor(width, height)
    def found = determinantOf(matrix)
    if (found.singular) {
        def sums = new double[width * height], counts = new int[width * height]
        for (int y = 0; y < source.getHeight(); y++) {
            for (int x = 0; x < source.getWidth(); x++) {
                long ny = Math.round(a * y + b * x + ty), nx = Math.round(c * y + d * x + tx)      // [y', x'] = M [y, x] + t
                if (ny < 0 || nx < 0 || ny >= height || nx >= width) continue
                int at = (int) (ny * width + nx)
                sums[at] += input.getf(x, y)
                counts[at]++
            }
        }
        for (int i = 0; i < sums.length; i++) if (counts[i] > 0) output.setf(i, (float) (sums[i] / counts[i]))
        return output
    }
    double det = found.det
    for (int y = 0; y < height; y++) {
        for (int x = 0; x < width; x++) {
            double ry = y - ty, rx = x - tx                   // invert  [y', x'] = M [y, x] + t
            double sy = (d * ry - b * rx) / det, sx = (-c * ry + a * rx) / det
            if (sy >= 0 && sx >= 0 && sy <= source.getHeight() - 1 && sx <= source.getWidth() - 1)
                output.setf(x, y, (float) input.getInterpolatedValue(sx, sy))
        }
    }
    return output
}

/** Sum |a - b| over the pixels where either is positive, relative to the sum of |b|: how far two warps of the same image are apart. */
double relativeDifference(FloatProcessor a, FloatProcessor b) {
    double sumDiff = 0, sumRef = 0
    for (int i = 0; i < a.getWidth() * a.getHeight(); i++) {
        double x = a.getf(i), y = b.getf(i)
        if (x > 0 || y > 0) { sumDiff += Math.abs(x - y); sumRef += Math.abs(y) }
    }
    return sumDiff / Math.max(sumRef, MIN_REFERENCE_SUM)
}

/** Say what became of a run: show the results of a complete one, a plain message for "nothing found", an error for a failure, a status line for the rest.
 *  Returns what tells the person (the tool's messages, an error), or null when there is nothing; the caller calls it once the run record is complete (see runAndShow).
 *  It opens a dialog only for a run from the menu; from a macro the text goes to the Log and the status bar (tellPerson). */
Closure reportOutcome(Map app, Map outcome, Map run, Map summary) {
    String title = "LabConstrictor: " + app.display_name
    if (outcome.complete) {
        summary.interpreter = outcome.outputs.diagnostics
        summary << showResults(app, outcome.outputs.results, run)
        List<String> messages = (run.messages ?: []) as List<String>      // already in the Log (showMessage)
        List displayErrors = (summary.display_errors ?: []) as List         // each already in the Log (showResults)
        if (messages || displayErrors) return {
            messages.each { tellPerson(title, it, false, true) }
            if (displayErrors) tellPerson(title, "The tool finished, but not everything could be shown:\n" + displayErrors.join("\n"), true, true)
        }
    } else if (outcome.status == "FAILED" && !outcome.cancelRequested && (outcome.error ?: "") =~ /^\[(no_match|no_result)\] /) {
        // an outcome ("nothing found"), not a fault: a plain message, not an error dialog
        summary.no_match_message = outcome.error.replaceFirst(/^\[[a-z_]+\] /, "")
        IJ.showStatus("LabConstrictor: " + summary.no_match_message)
        return { tellPerson(title, summary.no_match_message as String, false) }
    } else if (outcome.status in ["FAILED", "CRASHED"] && !outcome.cancelRequested) {
        summary.failure_message = failureMessage(outcome, summary)
        return { tellPerson(title, summary.failure_message as String, true) }
    } else {
        reportEnd(outcome, summary)
    }
    return null
}

/** A run that ended with no results and no fault (Cancel, or a status such as running): said in the status bar and the Log. After a Cancel that had
 *  to kill the worker it reads "cancelled (worker stopped)" like the Napari form: the person asked for the stop, so it is never called a crash. */
void reportEnd(Map outcome, Map summary) {
    def ended = !outcome.cancelRequested ? outcome.status.toLowerCase() : (outcome.status == "CRASHED" ? CANCELLED_AFTER_KILL : "cancelled")
    summary.status_line = "LabConstrictor: " + ended
    IJ.showStatus(summary.status_line)
    IJ.log("LabConstrictor: the run was " + ended + (outcome.cancelRequested && outcome.status == "CRASHED" ? ": " + crashHint(outcome) : ""))
    if (outcome.cancelRequested) lcLog("INFO", "the run was " + ended + " (Cancel was pressed)")
}

// ---- macro replay
/** Module stand-in for a macro call: same getInput(name) contract as the harvested dialog module, values from the options string. */
class MacroModule {
    Map values = [:]
    Map states = [:]                          // pixel-size parameter -> [state: user, value] when the macro gave one
    def getInput(String name) { values[name] }
}

/** Options string of a macro call (run("LabConstrictor Tools...", "app=[X] tool=[Y] image=a.tif ...")), or null for an interactive run. */
String macroOptions() {
    def given = System.clearProperty("lc.macro.options") ?: Macro.getOptions()   // consumed here: the menu command waits for this (see its hand-off)
    return given && given.trim() ? given : null
}

/** The dialog's choices as macro options (key -> text). Images by window title, or `<name>_file` for a file. */
Map<String, String> toMacroOptions(Map app, Map tool, def module) {
    def o = [app: app.name, tool: toolChoices(app).find { it[1].id == tool.id }[0]] as LinkedHashMap
    tool.inputs.each { p ->
        switch (p.type) {
            case ["image", "labels"]:
                def file = module.getInput(p.name + "_file") as File
                def imp = module.getInput(p.name)
                if (p.region_of && module.getInput("selection_" + p.name)) o["selection_" + p.name] = "true"
                if (file) o[p.name + "_file"] = file.path
                else if (imp && (p.required || module.getInput("use_" + p.name))) o[p.name] = imp instanceof ImagePlus ? imp.getTitle() : imp as String
                if (p.pick_channel && module.getInput(p.name + "_channel") != null) o[p.name + "_channel"] = module.getInput(p.name + "_channel").toString()
                break
            case ["table", "file", "folder"]:
                def f = module.getInput(p.name) as File
                if (f) o[p.name] = f.path
                break
            default:
                if (p.pixel_size_of) {                                           // a pixel size that is set is replayed as a value; unset stays out (the replay then follows the image)
                    def size = module.getInput(p.name) as Double
                    if (size != null && size > 0.0d) o[p.name] = size.toString()
                    break
                }
                if (p.nullable && !module.getInput("set_" + p.name)) break      // unset stays out of the macro
                def v = module.getInput(p.name)
                if (v != null) o[p.name] = v.toString()
        }
    }
    return o
}

/** Tell the macro recorder what this run was (only when the recorder is open); the command line becomes a replayable run(...). */
void recordRun(Map app, Map tool, def module) {
    try {
        if (!Recorder.record) return
        toMacroOptions(app, tool, module).each { k, v -> Recorder.recordOption(k, v) }
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {            // broad on purpose: recording must never break a run, but the failure is not hidden
        lcLog("WARNING", "could not record the run for the macro recorder: " + problem, problem)
        IJ.log("LabConstrictor: this run could not be recorded for the macro recorder (" + problem + ")")
    }
}

/** The keys of a macro options string (`key=value key=[value with spaces] flag`). */
List<String> macroKeys(String options) {
    def keys = []
    def matcher = options =~ /(\w+)(?:=(?:\[[^\]]*\]|\S*))?/
    while (matcher.find()) keys << matcher.group(1)
    return keys
}

/** Strict number parsing for macro values: the shared grammar (optional sign, digits with an optional fraction or only a fraction, optional exponent: nothing else, no
 *  spaces, no 1.5f, 1_0, hex floats), no NaN/Infinity, within the declared bounds or the form's own limits (+-(2**53 - 1) for a whole number, +-1e15 for a float):
 *  a value beyond a limit is refused, never clamped. The refusals are the worker's sentences with `, got 'x'` after them (see LCNumbers.parse). */
Number macroNumber(Map p, String text) { return lib("LCNumbers").parse(p, text) as Number }

/** The option names a replayed call may use for `tool`. */
List<String> allowedMacroKeys(Map tool) {
    return ["app", "tool"] + tool.inputs.collectMany { p -> [p.name] + (p.type in ["image", "labels"] ? [p.name + "_file"] : []) + (p.pick_channel ? [p.name + "_channel"] : []) + (p.region_of ? ["selection_" + p.name] : []) }
}

/** An image option of a replayed call: a file, the selection, or the window called `text`. */
void takeMacroImage(MacroModule module, Map p, String text, String fileText) {
    if (p.region_of && module.values["selection_" + p.name]) return          // the selection is the value (taken when the run starts)
    if (fileText) { module.values[p.name + "_file"] = new File(fileText); module.values["use_" + p.name] = true; return }
    if (text == null && !p.required) return
    if (text == null) throw new IllegalArgumentException(coded("missing_parameter", "'" + p.label + "' is required: give " + p.name + "=<window title> or " + p.name + "_file=<path> (a macro never guesses the current image)"))
    def imp = LCModule.imageOf(text)                                         // a window title, or "01.tif (2)" for the second window of that title
    if (imp == null) throw new IllegalArgumentException("'" + p.label + "': no open image" + (text ? " called '" + text + "'" : "") + " (use " + p.name + "=<window title> or " + p.name + "_file=<path>)")
    module.values[p.name] = imp; module.values["use_" + p.name] = true
}

/** A boolean option of a replayed call: absent is the default, a bare flag counts as true (macro convention). */
def macroBoolean(Map p, String text) {
    if (text == null) return p.default ?: false
    if (text.toLowerCase() in ["", "true", "1", "yes"]) return true
    if (text.toLowerCase() in ["false", "0", "no"]) return false
    throw new IllegalArgumentException("'" + p.label + "' must be true or false, got '" + text + "'")
}

/** The options of a replayed call that belong to parameter `p`, as the values the dialog would have given. */
void takeMacroParameter(MacroModule module, Map p, String options) {
    def text = Macro.getValue(options, p.name, null)
    def fileText = Macro.getValue(options, p.name + "_file", null)
    if (p.pick_channel) {                                                  // PickChannel: the channel to hand the tool (1 = first)
        def channelText = Macro.getValue(options, p.name + "_channel", null)
        module.values[p.name + "_channel"] = channelText == null ? 1 : macroNumber([type: "integer", label: p.label + " channel", minimum: 1], channelText)
    }
    if (p.nullable && !p.pixel_size_of && p.type in ["string", "integer", "float", "choice", "boolean"]) {   // optional, no default: not in the macro = unset
        module.values["set_" + p.name] = text != null
        if (text == null) return
    }
    if (text == null && p.required && p.type in ["integer", "float", "boolean", "string", "choice"] && !p.pixel_size_of)   // a macro never invents a value the tool did not default
        throw new IllegalArgumentException(coded("missing_parameter", "'" + p.label + "' is required: give " + p.name + "=<value>"))
    if (p.region_of) module.values["selection_" + p.name] = (Macro.getValue(options, "selection_" + p.name, "false") ?: "true").toLowerCase() in ["true", "1", "yes"]   // a bare flag counts as true
    switch (p.type) {
        case ["image", "labels"]: takeMacroImage(module, p, text, fileText); break
        case ["table", "file", "folder"]:
            if (text) module.values[p.name] = new File(text)
            break
        case "boolean": module.values[p.name] = macroBoolean(p, text); break
        case "integer":
            module.values[p.name] = text == null ? (fitsInt(p.default ?: 0) ? (p.default ?: 0) as Integer : p.default as Long) : macroNumber(p, text)
            break
        case "float":
            if (p.pixel_size_of) {                                               // a pixel size the macro gives is entered (`user`); one it leaves out follows the image, never the default
                module.values[p.name] = text == null ? 0.0d : macroNumber(p, text) as Double
                if (text != null) module.states[p.name] = [state: "user", value: module.values[p.name]]
                break
            }
            module.values[p.name] = text == null ? (p.default ?: 0) as Double : macroNumber(p, text)
            break
        case "choice":
            if (text != null && declaredChoice(p, text) == null) throw new IllegalArgumentException("'" + p.name + "' must be one of " + choicesText(p) + ", got '" + text + "'")
            module.values[p.name] = text == null ? (p.default != null ? p.default : p.choices[0]) : declaredChoice(p, text)
            break
        default:
            module.values[p.name] = text == null ? (p.default ?: "") : text
    }
}

/** Build the module values for a replayed call; unknown options, tools or parameters, missing images and invalid values raise IllegalArgumentException (shown, logged). */
MacroModule moduleFromMacro(Map tool, String options) {
    def allowed = allowedMacroKeys(tool)
    def unknown = macroKeys(options).findAll { !(it in allowed) }
    if (unknown) throw new IllegalArgumentException("unknown option" + (unknown.size() > 1 ? "s " : " ") + unknown.collect { "'" + it + "'" }.join(", ") +
                                                    " (the tool accepts: " + allowed.findAll { it != "app" && it != "tool" }.join(", ") + ")")
    def module = new MacroModule()
    tool.inputs.each { p -> takeMacroParameter(module, p, options) }
    return module
}

/** Replay of a recorded macro: no choosers, no dialog. Returns [app, tool, module], or [aborted: true, result: ...] after reporting why not. */
Map requestFromMacro(Map found, String macro, Map summary) {
    def appText = Macro.getValue(macro, "app", "") ?: ""
    def toolText = Macro.getValue(macro, "tool", "") ?: ""
    def appName = found.apps.keySet().find { it.equalsIgnoreCase(appText) }
    if (appName == null) return [aborted: true, result: failEarly(summary, "unknown app '" + Macro.getValue(macro, "app", "") + "' (registered: " + found.apps.keySet().join(", ") + ")")]
    def app = found.apps[appName]
    summary.unit_catalog = useUnitCatalog(app)
    def tool = toolChoices(app).find { it[0].equalsIgnoreCase(toolText) }?.getAt(1) ?: app.schema.tools.find { it.label.equalsIgnoreCase(toolText) || it.id == Macro.getValue(macro, "tool", "") }
    if (tool == null) return [aborted: true, result: failEarly(summary, "unknown tool '" + Macro.getValue(macro, "tool", "") + "' in " + appName + " (tools: " + app.schema.tools.collect { it.label }.join(", ") + ")")]
    def module
    try { module = moduleFromMacro(tool, macro) } catch (IllegalArgumentException | NumberFormatException problem) { return [aborted: true, result: failEarly(summary, problem.message ?: problem.toString())] }
    summary.replayed_from_macro = true
    return [app: app, tool: tool, module: module]
}

/** A call that cannot start (bad macro options): say why in the log, the Log window, the status bar and (from the menu only) a dialog, and finish with the error. */
def failEarly(Map summary, String message) {
    lcLog("ERROR", "macro call rejected: " + message)
    tellPerson("LabConstrictor", message, true, true)
    IJ.log("LabConstrictor: " + message)
    return hooks.finish(summary + [error: message])
}

// ---- copy as command (same text as labconstrictor_tools.command)
// the Unicode categories Python's str.isprintable() refuses (everything except the ASCII space among the separators)
@Field final List<Integer> NOT_PRINTABLE_TYPES = [Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                                                  Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR].collect { it as int }
@Field final Map<Integer, String> PYTHON_ESCAPES = [(0x5c): "\\\\", (0x27): "\\'", (0x0a): "\\n", (0x0d): "\\r", (0x09): "\\t"]   // backslash, quote, newline, return, tab
@Field final int SPACE_CODE_POINT = 0x20
@Field final String REGION_PLACEHOLDER = "region.tif"   // what a command line names for a selection the host sent as a label image
@Field final Map<String, String> FILE_PLACEHOLDERS = [image: "image.tif", labels: "labels.tif", table: "table.csv", file: "file", folder: "folder"]

@Field final String WINDOWS_SAFE = "-_.:/\\=+,"      // besides letters and digits, what a Windows argument may hold unquoted (labconstrictor_tools.command.WINDOWS_SAFE)
@Field final String BACKSLASH = "\\"
@Field final String DOUBLE_QUOTE = '"'

/** One argument for a Windows command line by the rules of the C runtime / CommandLineToArgvW (labconstrictor_tools.command._quote_windows): backslashes
 *  are literal, except that a run of them in front of a `"` is doubled (and the `"` escaped), and so is a run at the end, which sits in front of the closing quote. */
String windowsQuoted(String text) {
    if (text && text.codePoints().allMatch { int c -> Character.isLetterOrDigit(c) || WINDOWS_SAFE.indexOf(c) >= 0 }) return text
    def out = new StringBuilder(DOUBLE_QUOTE)
    int run = 0                                           // backslashes seen since the last other character
    text.each { String c ->
        if (c == BACKSLASH) { run++; return }
        out.append(BACKSLASH * (c == DOUBLE_QUOTE ? 2 * run + 1 : run)).append(c)
        run = 0
    }
    return out.append(BACKSLASH * (2 * run)).append(DOUBLE_QUOTE).toString()
}

/** `text` quoted for a POSIX shell, or for Windows cmd when `windows` (same rules as labconstrictor_tools.command.quote). */
String shellQuote(String text, boolean windows) {
    if (windows) return windowsQuoted(text)
    return (text && text ==~ /[A-Za-z0-9_@%+=:,.\/-]+/) ? text : "'" + text.replace("'", "'\"'\"'") + "'"
}

/** The values a command line needs: the file behind each image (its own file, or the file the open image came from), else a placeholder; the notes
 *  for what a command line cannot say (a selection, one channel). Same sentences as the QuPath form. */
Map commandValues(Map tool, Map inputs, Map images, Map modifiers) {
    def values = [:], missing = [], notes = []
    tool.inputs.each { p ->
        def value = inputs[p.name]
        if (p.type in ["image", "labels"]) {
            def source = images[p.name]
            def path = source instanceof ImagePlus ? ((source.getOriginalFileInfo()?.directory && source.getOriginalFileInfo()?.fileName) ? new File(source.getOriginalFileInfo().directory, source.getOriginalFileInfo().fileName).path : null)
                     : source instanceof String ? source : null
            if (modifiers[p.name]?.selection) {
                path = REGION_PLACEHOLDER
                notes << ("# " + p.name + ": the selection cannot be copied; save it as a label image and put its path here")
            }
            if (modifiers[p.name]?.channel != null)
                notes << ("# " + p.name + ": the host sent only channel " + modifiers[p.name].channel + "; the command sends the whole file")
            if (path != null) values[p.name] = path
        } else if (value != null) values[p.name] = value
        if (p.type in FILE_PLACEHOLDERS.keySet() && p.required && values[p.name] == null) { values[p.name] = FILE_PLACEHOLDERS[p.type]; missing << p.name }
    }
    return [values: values, missing: missing, notes: notes]
}

/** One character of a Python string literal the way `repr` writes it: \n \r \t, quote and backslash escaped, other characters that are not printable
 *  (controls, format characters, line separators, unassigned code points) as \xNN, \uNNNN or \UNNNNNNNN. */
String pythonEscaped(int codePoint) {
    if (PYTHON_ESCAPES.containsKey(codePoint)) return PYTHON_ESCAPES[codePoint]
    boolean printable = codePoint == SPACE_CODE_POINT || !(Character.getType(codePoint) in NOT_PRINTABLE_TYPES)
    if (printable) return new String(Character.toChars(codePoint))
    return codePoint <= 0xff ? String.format("\\x%02x", codePoint) : codePoint <= 0xffff ? String.format("\\u%04x", codePoint) : String.format("\\U%08x", codePoint)
}

/** `value` as a Python literal (True / False, a number, or a quoted string): the only quoting used in the Python snippet. */
String pythonLiteral(def value) {
    if (value instanceof Boolean) return value ? "True" : "False"
    if (value instanceof Number) return value.toString()
    def text = value.toString()
    def literal = new StringBuilder("'")
    text.codePoints().forEach { int codePoint -> literal.append(pythonEscaped(codePoint)) }
    return literal.append("'").toString()
}

/** A client.run_once snippet that repeats the run; every name and value goes through pythonLiteral. */
String pythonSnippet(Map app, Map tool, List given, Map values, String note) {
    def body = given ? "{\n" + given.collect { "    " + pythonLiteral(it.name) + ": " + pythonLiteral(values[it.name]) + "," }.join("\n") + "\n}" : "{}"
    return note + "from labconstrictor_tools import client\n\ntask = client.run_once(" + pythonLiteral(app.name) + ", " + pythonLiteral(tool.id) + ", " + body + ")\n" +
           'print(task.status, task.outputs if task.status == "COMPLETE" else task.error)'
}

/** One terminal command line that repeats the run; every word of it goes through shellQuote (never string-built any other way). */
String terminalLine(Map app, Map tool, List given, Map values, String note) {
    boolean windows = !isPosixHost()
    def parts = [app.python as String, "-m", "labconstrictor_tools", "run", app.name as String, tool.id as String].collect { shellQuote(it, windows) }
    given.each { p ->
        def v = values[p.name]
        parts << shellQuote(p.name + "=" + (v instanceof Boolean ? (v ? "true" : "false") : v.toString()), windows)
    }
    return note + parts.join(" ")
}

/** The text that repeats a run outside Fiji: kind "terminal" (one command line) or "python" (a client.run_once snippet), with a note line when a file had to be a placeholder. */
String commandText(String kind, Map app, Map tool, Map built) {
    def head = (built.missing ? ["# replace the file for: " + built.missing.join(", ")] : []) + built.notes
    def note = head ? head.join("\n") + "\n" : ""
    def given = tool.inputs.findAll { built.values.containsKey(it.name) }
    return kind == "python" ? pythonSnippet(app, tool, given, built.values, note) : terminalLine(app, tool, given, built.values, note)
}

/** Put `text` on the system clipboard. Returns null, or what went wrong (no clipboard here: headless, or locked by another program). */
String putOnClipboard(String text) {
    try {
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(text), null)
        return null
    } catch (java.awt.HeadlessException | IllegalStateException | SecurityException problem) {
        lcLog("WARNING", "clipboard not available: " + problem, problem)
        return problem.toString()
    }
}

/** Menu entry "Copy last run as command": the command of the last run (kind=terminal or kind=python) goes on the clipboard; nothing is run. */
def copyLastRun(String macro, Map summary) {
    def file = new File(new File(lcHome(), "state"), "last_command.json")
    if (!file.isFile()) return failEarly(summary, "nothing to copy yet: run a tool first")
    def last = new JsonSlurper().parseText(file.getText("UTF-8"))
    def kind = Macro.getValue(macro, "kind", "terminal")
    def text = kind == "python" ? last.python : last.terminal
    def clipboardError = putOnClipboard(text)
    if (clipboardError == null) {
        IJ.log("LabConstrictor: copied the " + kind + " command of the last run (" + last.app + ": " + last.tool + "):\n" + text)
        IJ.showStatus("LabConstrictor: copied the last run as a " + kind + " command")
    } else {
        summary.clipboard_error = clipboardError
        IJ.log("LabConstrictor: could not copy to the clipboard (" + clipboardError + "); the " + kind + " command of the last run (" + last.app + ": " + last.tool + ") is:\n" + text)
    }
    return hooks.finish(summary + [copied_last: text, copied_kind: kind])
}

/** Log the command that repeats this run outside Fiji and keep it for "Copy last run as command". Never breaks a run. */
void rememberCommand(Map app, Map tool, Map inputs, Map images, Map summary) {
    try {
        def built = commandValues(tool, inputs, images, summary.modifiers ?: [:])
        summary.command_line = commandText("terminal", app, tool, built)
        summary.python_snippet = commandText("python", app, tool, built)
        IJ.log("LabConstrictor: to repeat this run outside Fiji, copy from here:\n" + summary.command_line + "\n--- or in Python:\n" + summary.python_snippet)
        def stateDir = new File(lcHome(), "state"); stateDir.mkdirs()
        new File(stateDir, "last_command.json").setText(groovy.json.JsonOutput.toJson([app: app.name, tool: tool.id, terminal: summary.command_line, python: summary.python_snippet]), "UTF-8")
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {          // broad on purpose: the copyable command is a convenience and must never break a run; the failure is shown, not hidden
        lcLog("WARNING", "could not build the command text: " + problem, problem)
        IJ.log("LabConstrictor: could not build the command to repeat this run (" + problem + ")")
        summary.command_error = problem.toString()
    }
}

/** Null when the Tools of `app` can write run records (labconstrictor-tools 0.3.0a1 or newer, with the three `runs` helpers); else the sentence that refuses the run.
 *  A helper that cannot be run at all refuses as well, with its own sentence: nothing is started without a record. */
String runRecordProblem(Map app) {
    try {
        return lib("LCRunRecord").problem(app, lcHome(), SCRUBBED_ENV) as String
    // groovylint-disable-next-line CatchException
    } catch (Exception problem) {
        lcLog("ERROR", "the Tools of " + app.name + " could not be asked: " + problem, problem)
        return "The Tools of '" + app.name + "' could not be asked whether they can write run records (" + problem.message + "). Nothing was started."
    }
}

// ---- entry point
/** Export the inputs into a job folder (removed whatever happens), run the tool and show what came back. */
def runRequest(Map app, Map tool, def module, Map summary) {
    String toolsProblem = runRecordProblem(app)
    if (toolsProblem != null) {                                   // the record is part of a run: no run with a Tools that cannot write it
        lcLog("ERROR", "refused: " + toolsProblem)
        tellPerson("LabConstrictor", toolsProblem, true, true)
        IJ.log("LabConstrictor: " + toolsProblem)
        return hooks.finish(summary + [error: toolsProblem])
    }
    def jobDir = Files.createTempDirectory("lcjob_fiji_").toFile()
    try {                                                        // the folder goes whatever happens from here on
        List exported
        summary.calibration_states = module.states ?: [:]          // the state of each pixel-size field when the person clicked OK (2.2)
        try {
            exported = exportInputs(tool, module, jobDir)
        } catch (IllegalArgumentException problem) {           // missing file, nothing chosen for a required image, a number beyond a limit: nothing is run, and it is said everywhere
            lcLog("INFO", "run refused: " + problem.message)
            IJ.log("LabConstrictor: " + problem.message)
            tellPerson("LabConstrictor", problem.message, true, true)
            return hooks.finish(summary + [error: problem.message])
        }
        def (inputs, images, modifiers, frames) = exported
        summary.modifiers = modifiers
        summary.frames = describeFrames(frames)
        runAndShow(app, tool, inputs, [app: app, tool: tool, images: images, frames: frames, kept: newRetentionState(app, tool, summary), jobDir: jobDir], summary)
        if (summary.status == "COMPLETE") rememberDepends(app, tool, inputs)
    } finally {
        removeFolder(jobDir, "job folder of the run")
    }
    hooks.finish(summary)
}

/** One run of the plugin: find the apps, take the request from the macro options or the dialogs, then run it. From the menu, the tool's form then comes back
 *  for the next run until the person presses Cancel (runAgain). A call from a macro runs once, with or without options: SciJava shows no dialog to a macro
 *  (it takes the starting values), so a form that came back would run again and again with nobody to press Cancel. A call from a macro also opens no
 *  message or error dialog (quietRun). */
def labConstrictorRun() {
    hooks.setup()
    def started = System.nanoTime()
    def summary = newSummary()
    def macro = macroOptions()        // read first: the menu command waits until it is taken, and it decides whether dialogs may open
    boolean copying = macro && macro =~ /(^|\s)copy_last(=|\s|$)/
    // "Copy last run as command" always arrives with copy_last=true (its command adds it), and with macro_call=true when a macro called it (its command
    // knows: it runs on the macro's thread): it is a macro call then, or when more options came with it
    boolean macroCall = copying && macro =~ /(^|\s)macro_call=true(\s|$)/
    String given = copying ? macro.replaceFirst(/(^|\s)copy_last(=\S*)?/, "").replaceFirst(/(^|\s)macro_call=true/, "").trim() : macro
    quietRun = given || macroCall || IJ.isMacro() || java.awt.GraphicsEnvironment.isHeadless()
    def found = discoverApps()
    summary.timings.discovery_s = (System.nanoTime() - started) / NANOS_PER_SECOND
    if (!found.apps) return reportNoApps(found, summary)

    if (copying) return copyLastRun(macro, summary)   // menu entry "Copy last run as command": no dialog, nothing is run
    def request = macro ? requestFromMacro(found, macro, summary) : requestFromDialog(found, summary)
    if (request.aborted) return request.result
    def result = runRequest(request.app, request.tool, request.module, summary)
    return (macro || IJ.isMacro()) ? result : runAgain(found, request, summary, result)
}

/** Entry point: anything unexpected is logged with its stack trace and shown with the log's location. */
def labConstrictorMain() {
    lcLog("INFO", "---- session start: " + IJ.getFullVersion() + " java=" + System.getProperty("java.version") + " os=" + System.getProperty("os.name") + " LC_HOME=" + lcHome())
    try {
        return labConstrictorRun()
    // groovylint-disable-next-line CatchThrowable
    } catch (Throwable problem) {          // the entry point: broad on purpose (anything, even an Error, must end in the log and a dialog, never a silent script)
        lcLog("ERROR", "unexpected failure: " + problem, problem)
        tellPerson("LabConstrictor", "Unexpected error: " + problem + "\n\nThe full report is in the log file:\n" + new File(lcHome(), "logs/labconstrictor.log").path, true)
        return hooks.finish([error: problem.toString()])
    }
}

labConstrictorMain()
