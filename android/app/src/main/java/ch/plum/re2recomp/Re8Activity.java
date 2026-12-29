package ch.plum.re2recomp;

/** RE2's game screen, menu and HUD, running the RE8 (Village, Direct3D 12) engine in its own process. */
public class Re8Activity extends Re2Activity {
    @Override protected String[] getLibraries() {
        return new String[] { "SDL3", "re8main" };
    }
}
