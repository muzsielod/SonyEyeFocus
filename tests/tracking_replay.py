"""Run the production filter and selector on a host JDK 11+ without Sony hardware."""
from pathlib import Path
import subprocess
import tempfile

source = (Path(__file__).resolve().parents[1] / "app/src/main/java/com/muzsielod/sonyeyefocus/LiveViewActivity.java").read_text()


def member(signature):
    start = source.index(signature)
    return source[start:source.index("\n    }", start) + 6]


program = """
class TrackingReplay {
    static class Point {
        int x, y;
        Point(int x, int y) { this.x = x; this.y = y; }
    }
    static class EyeFocusSettings {
        static final int EYE_LEFT = 1, EYE_RIGHT = 2;
        static int clamp(int x, int low, int high) { return Math.max(low, Math.min(x, high)); }
    }
    Point leftEyePoint, rightEyePoint;
    boolean autoSelectedLeft = true, selectedLeftSide, pendingAutoEyeSelectionLeft;
    int pendingAutoEyeSelectionFrames, eyeSelection;
""" + member("private static final class EyePointFilter") + member("private Point selectEye(") + """
    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
    public static void main(String[] args) {
        for (float sensitivity : new float[]{0.24f, 0.40f, 0.58f})
        for (int step : new int[]{33, 50, 100})
        for (int dx : new int[]{-200, 200}) {
            EyePointFilter f = new EyePointFilter();
            Point origin = new Point(0, 0), jump = new Point(dx, -dx);
            f.update(origin, 1000, sensitivity);
            check(f.update(jump, 1000 + step, sensitivity).x == 0 && !f.acceptedSample(), "spike");
            f.update(origin, 1000 + 2 * step, sensitivity);
            check(f.displayPoint().x == 0 && f.displayPoint().y == 0, "reverse prediction");
            f.update(jump, 1000 + 3 * step, sensitivity);
            check(f.update(jump, 1000 + 4 * step, sensitivity).x == dx && f.acceptedSample(), "real move");
        }
        EyePointFilter f = new EyePointFilter();
        f.update(new Point(0, 0), 1000, .4f);
        f.update(new Point(400, 0), 1100, .4f);
        check(f.update(null, 1300, .4f) != null && !f.acceptedSample(), "blink");
        check(f.update(null, 1301, .4f) == null && f.displayPoint() == null, "expired hold");
        check(f.update(new Point(500, 0), 1400, .4f).x == 500, "reacquisition");
        check(f.update(null, 2100, .4f) == null, "late first missing sample");

        TrackingReplay a = new TrackingReplay();
        Point left = new Point(250, 0), right = new Point(100, 0);
        a.leftEyePoint = left;
        a.rightEyePoint = right;
        check(a.selectEye(true) == left, "first observation");
        check(a.selectEye(false) == left, "held eye");
        check(a.selectEye(true) == left, "interrupted pair");
        a.rightEyePoint = null;
        check(a.selectEye(false) == left, "single eye");
        a.rightEyePoint = right;
        check(a.selectEye(true) == left && a.selectEye(true) == right, "confirmed switch");
        a.eyeSelection = EyeFocusSettings.EYE_LEFT;
        check(a.selectEye(true) == left, "manual left");
        a.leftEyePoint = null;
        check(a.selectEye(false) == right, "manual fallback");
        System.out.println("Tracking replay passed");
    }
}
"""

with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp) / "TrackingReplay.java"
    path.write_text(program)
    subprocess.run(["java", str(path)], check=True)
