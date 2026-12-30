/*
 * Homestead - a replacement home screen for Fire TV.
 * Copyright (C) 2026 Homestead contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms
 * of the GNU General Public License as published by the Free Software Foundation, either
 * version 3 of the License, or (at your option) any later version. It is distributed in
 * the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details. You should have received a copy of the GNU General
 * Public License along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.homestead.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Debloat as a checklist: tick whole groups or single packages, then apply them together.
 *
 * DebloatPanel's own rows act the moment they are pressed. Here a tick only says how a
 * package should end up (ticked = off), and nothing is sent to the TV until Apply. The ticks
 * start out matching the TV, so clearing one switches that package back on.
 *
 * The Extras are split into the safe ones and the ones marked caution, so ticking a group
 * never takes a feature such as Prime Video along with the tutorials. Amazon's launcher is
 * left out: it is risky, and its row on the Debloat page asks for a second press.
 */
final class DebloatPicker {

    private static final int OK = 0xFFA7D28F;
    private static final int WARN = 0xFFE8C468;
    private static final int BAD = 0xFFE89A8A;
    private static final int MUTED = 0xFF7F8FA0;

    private final Context c;
    private final SettingsPanel.Host host;
    private final Runnable after;
    private final Panel p;
    private final List<Group> groups = new ArrayList<Group>();
    private final Panel.Row applyTop, applyEnd, result;
    private boolean busy;

    /** @param after run when packages have changed, so the page below can catch up */
    static View build(Context c, SettingsPanel.Host host, Runnable after) {
        return new DebloatPicker(c, host, after).p.root;
    }

    private DebloatPicker(final Context c, final SettingsPanel.Host host, Runnable after) {
        this.c = c;
        this.host = host;
        this.after = after;
        p = new Panel(c, c.getString(R.string.db_pick), c.getString(R.string.db_pick_sub));
        AdbBridge.init(c);

        applyTop = addApply();
        result = p.addStatus(c.getString(R.string.setup_last));

        addGroup(Debloat.groupName(c, Debloat.GROUP_ADS), Debloat.GROUP_ADS, false, null);
        addGroup(Debloat.groupName(c, Debloat.GROUP_TELEMETRY), Debloat.GROUP_TELEMETRY, false, null);
        addGroup(Debloat.groupName(c, Debloat.GROUP_EXTRAS), Debloat.GROUP_EXTRAS, false, null);
        addGroup(Debloat.groupName(c, Debloat.GROUP_VOICE), Debloat.GROUP_VOICE, true,
                c.getString(R.string.db_alexa_why));
        addGroup(c.getString(R.string.db_pick_features), Debloat.GROUP_EXTRAS, true,
                c.getString(R.string.db_caution_why));

        p.addHeader(c.getString(R.string.set_debloat));
        applyEnd = addApply();
        p.addRow(c.getString(R.string.set_back), "", new Runnable() {
            public void run() { host.closePanel(); }
        });
        p.addText(c.getString(R.string.db_pick_left_out));

        reload();

        final AdbBridge.Listener listener = new AdbBridge.Listener() {
            public void onAdbState(int state, String detail) { paintApply(); }
        };
        p.root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) { AdbBridge.addListener(listener); }
            public void onViewDetachedFromWindow(View v) { AdbBridge.removeListener(listener); }
        });
    }

    private Panel.Row addApply() {
        return p.addRow("", "", new Runnable() {
            public void run() { apply(); }
        }).setHelp(c.getString(R.string.db_pick_note));
    }

    // ---------------------------------------------------------------- groups and items

    /** Adds the catalogue entries of one kind that this TV has; nothing if it has none. */
    private void addGroup(String name, int group, boolean caution, String why) {
        List<Debloat.Entry> here = new ArrayList<Debloat.Entry>();
        for (int i = 0; i < Debloat.CATALOGUE.length; i++) {
            Debloat.Entry e = Debloat.CATALOGUE[i];
            if (e.group != group || e.caution != caution || e.risky) continue;
            if (Debloat.stateOf(c, e.pkg) != Debloat.ABSENT) here.add(e);
        }
        if (here.isEmpty()) return;

        p.addHeader(name);
        final Group g = new Group(why);
        for (int i = 0; i < here.size(); i++) g.items.add(new Item(g, here.get(i), why));
        groups.add(g);
    }

    private final class Group {
        final Tick tick = new Tick(c);
        final Panel.Row row;
        final List<Item> items = new ArrayList<Item>();

        Group(String why) {
            row = p.addRow(c.getString(R.string.db_pick_all), "", new Runnable() {
                public void run() { toggle(); }
            }).setSwatch(tick);
            row.setHelp(c.getString(R.string.db_pick_all_help) + (why == null ? "" : "\n\n" + why));
        }

        /** Tick everything the group can switch off, or clear it if that is already ticked. */
        void toggle() {
            if (busy) return;
            boolean all = true;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).inGroup() && !items.get(i).ticked) all = false;
            }
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                if (!it.inGroup()) continue;
                it.ticked = !all;
                it.paint();
            }
            paint();
            paintApply();
        }

        void paint() {
            int on = 0, of = 0;
            for (int i = 0; i < items.size(); i++) {
                if (!items.get(i).inGroup()) continue;
                of++;
                if (items.get(i).ticked) on++;
            }
            tick.set(on == 0 ? Tick.NONE : on == of ? Tick.ALL : Tick.SOME);
            row.setValue(c.getString(R.string.db_pick_count, on, of));
            row.setValueColor(MUTED);
            row.cell.setEnabled(of > 0);
        }
    }

    private final class Item {
        final Debloat.Entry entry;
        final Tick tick = new Tick(c);
        final Panel.Row row;
        /** Why it may not be changed, or null. */
        String locked;
        /** Fire OS turned down switching it off before; it can still be tried on its own. */
        boolean refused;
        boolean ticked;
        int state;

        Item(final Group g, Debloat.Entry e, String why) {
            entry = e;
            row = p.addRow(c.getString(e.title), "", new Runnable() {
                public void run() {
                    if (busy || locked != null || state == Debloat.ABSENT) return;
                    ticked = !ticked;
                    paint();
                    g.paint();
                    paintApply();
                }
            }).setSwatch(tick);
            if (e.caution) row.setBadge(c.getString(R.string.db_caution));
            row.setHelp(c.getString(e.note) + (why == null ? "" : "\n\n" + why) + "\n\n" + e.pkg);
        }

        void load(Set<String> refusedBefore) {
            state = Debloat.stateOf(c, entry.pkg);
            locked = Debloat.protectionReason(c, entry.pkg);
            refused = state == Debloat.ENABLED && refusedBefore.contains(entry.pkg);
        }

        boolean inGroup() { return locked == null && !refused && state != Debloat.ABSENT; }

        boolean changed() {
            return locked == null && state != Debloat.ABSENT
                    && ticked != (state == Debloat.DISABLED);
        }

        void paint() {
            tick.set(ticked ? Tick.ALL : Tick.NONE);
            boolean off = state == Debloat.DISABLED;
            if (locked != null) {
                row.setValue(locked);
                row.setValueColor(MUTED);
            } else if (state == Debloat.ABSENT) {
                row.setValue(c.getString(R.string.db_not_present));
                row.setValueColor(MUTED);
            } else if (changed()) {
                row.setValue(c.getString(off ? R.string.db_pick_will_on : R.string.db_pick_will_off));
                row.setValueColor(WARN);
            } else if (refused) {
                row.setValue(c.getString(R.string.db_pick_refused));
                row.setValueColor(MUTED);
            } else {
                row.setValue(c.getString(off ? R.string.v_off : R.string.v_on));
                row.setValueColor(off ? OK : MUTED);
            }
            row.cell.setEnabled(locked == null && state != Debloat.ABSENT);
        }
    }

    /** Read every package's state again and set the ticks to match. */
    private void reload() {
        Set<String> refused = Prefs.refusedByFireOs(c);
        for (int i = 0; i < groups.size(); i++) {
            Group g = groups.get(i);
            for (int j = 0; j < g.items.size(); j++) {
                Item it = g.items.get(j);
                it.load(refused);
                it.ticked = it.state == Debloat.DISABLED;
                it.paint();
            }
            g.paint();
        }
        paintApply();
    }

    // ---------------------------------------------------------------- applying

    private List<Item> changes() {
        List<Item> out = new ArrayList<Item>();
        for (int i = 0; i < groups.size(); i++) {
            List<Item> items = groups.get(i).items;
            for (int j = 0; j < items.size(); j++) {
                if (items.get(j).changed()) out.add(items.get(j));
            }
        }
        return out;
    }

    private void paintApply() {
        int n = changes().size();
        String label = n == 0 ? c.getString(R.string.db_pick_none)
                : c.getResources().getQuantityString(R.plurals.db_pick_apply, n, n);
        String value = busy ? c.getString(R.string.setup_log_working)
                : n > 0 && !AdbBridge.canRun(c) ? c.getString(R.string.db_connect_first) : "";
        Panel.Row[] both = { applyTop, applyEnd };
        for (int i = 0; i < both.length; i++) {
            both[i].setLabel(label);
            both[i].setValue(value);
            both[i].setValueColor(WARN);
            // Kept enabled while busy, so the focus stays where the user left it.
            both[i].cell.setEnabled(busy || n > 0);
        }
    }

    private void apply() {
        if (busy) return;
        if (!AdbBridge.canRun(c)) {
            // The ticks are still here when that page closes.
            host.showPanel(SetupPanel.build(c, host));
            return;
        }
        final List<Item> batch = changes();
        if (batch.isEmpty()) return;
        final String[] cmds = new String[batch.size()];
        final boolean[] off = new boolean[batch.size()];
        for (int i = 0; i < cmds.length; i++) {
            Item it = batch.get(i);
            off[i] = it.ticked;
            cmds[i] = it.ticked ? AdbBridge.disableCommand(it.entry.pkg)
                    : AdbBridge.enableCommand(it.entry.pkg);
        }
        busy = true;
        result.setValue(c.getString(R.string.db_working_on, cmds.length));
        result.setValueColor(WARN);
        paintApply();
        AdbBridge.runRetry(cmds, new AdbBridge.Callback() {
            public void onDone(boolean ok, String out) {
                busy = false;
                if (!AdbBridge.ran(out)) {
                    // Nothing was sent: keep the ticks for another try.
                    result.setValue(c.getString(R.string.db_could_not_connect));
                    result.setValueColor(BAD);
                    paintApply();
                    return;
                }
                int done = 0;
                for (int i = 0; i < cmds.length; i++) {
                    String pkg = batch.get(i).entry.pkg;
                    boolean isOff = Debloat.stateOf(c, pkg) == Debloat.DISABLED;
                    Prefs.noteDisabled(c, pkg, isOff);
                    if (off[i]) {
                        Prefs.noteRefused(c, pkg, !isOff && Debloat.refusedIn(out, pkg));
                    }
                    if (isOff == off[i]) done++;
                }
                result.setValue(c.getString(R.string.db_pick_done, done, cmds.length));
                result.setValueColor(done == cmds.length ? OK : WARN);
                reload();
                after.run();
            }
        });
    }

    // ---------------------------------------------------------------- the tick box

    /** A tick box in colours that read on a row with and without focus. */
    private static final class Tick extends Drawable {
        static final int NONE = 0, SOME = 1, ALL = 2;
        private static final int EDGE = 0xFF77899E, FILL = 0xFF2E7BD6;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float size, line;
        private int mode = NONE;

        Tick(Context c) {
            size = AppModel.dp(c, 20);
            line = AppModel.dp(c, 2);
            paint.setStrokeWidth(line);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void set(int m) { mode = m; invalidateSelf(); }

        @Override public void draw(Canvas canvas) {
            float x = getBounds().exactCenterX(), y = getBounds().exactCenterY();
            float r = size / 2f - line / 2f;
            box.set(x - r, y - r, x + r, y + r);
            paint.setStyle(mode == NONE ? Paint.Style.STROKE : Paint.Style.FILL_AND_STROKE);
            paint.setColor(mode == NONE ? EDGE : FILL);
            canvas.drawRoundRect(box, line * 2f, line * 2f, paint);
            if (mode == NONE) return;
            paint.setColor(0xFFFFFFFF);
            if (mode == SOME) {
                canvas.drawLine(x - r * 0.5f, y, x + r * 0.5f, y, paint);
            } else {
                canvas.drawLine(x - r * 0.55f, y + r * 0.05f, x - r * 0.12f, y + r * 0.48f, paint);
                canvas.drawLine(x - r * 0.12f, y + r * 0.48f, x + r * 0.58f, y - r * 0.42f, paint);
            }
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
