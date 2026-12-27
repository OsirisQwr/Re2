package ch.plum.re2recomp;

public class HudLayoutTest {
    public static void main(String[] args) {
        // what the old shoulder editor stored is taken over: LB placed, LT only resized
        float[] old = {.2f,.3f, -1,-1, -1,-1, -1,-1,  -1,-1,130,-1};
        HudLayout l = HudLayout.fromShoulders(old);
        assert l.get("lb").x == .2f && l.get("lb").y == .3f && l.get("lb").size == 100;
        assert l.get("lt").size == 130 && !l.get("lt").placed();
        assert l.get("rb").untouched() && l.get("rt").untouched();

        l = new HudLayout();
        l.get("a").x = .5f; l.get("a").y = .25f; l.get("a").size = 150;
        l.get("rt").icon = "f:icon1.png";
        l.get("b");                                   // looked at, never changed: not stored
        String text = l.serialize();
        assert !text.contains("b,");
        HudLayout back = HudLayout.parse(text);
        assert back.serialize().equals(text) : back.serialize();
        assert back.get("a").x == .5f && back.get("a").size == 150 && back.get("rt").icon.equals("f:icon1.png");

        back.reset("a");
        assert back.get("a").untouched() && !back.get("rt").untouched();
        back.reset();
        assert back.serialize().isEmpty();

        assert HudLayout.parse(null).serialize().isEmpty();
        assert HudLayout.parse("junk;x,a,b,c,;,1,1,100,;").serialize().isEmpty();
        assert HudLayout.parse("a,9,9,9999,;").get("a").size == HudLayout.MAX;
        assert !HudLayout.parse("a,9,9,100,b:run;").get("a").placed();
        System.out.println("HudLayoutTest ok");
    }
}
