package org.zkaleejoo.grave;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import org.bukkit.entity.ArmorStand;
import org.zkaleejoo.utils.MessageUtils;

final class GraveHologramCountdown implements Runnable {

    private static final String TIME_LEFT = "{time_left}";

    private final long despawnAtMillis;
    private final Runnable onInvalidHologram;
    private final LongSupplier clockMillis;
    private final List<ArmorStand> allStands = new ArrayList<>();
    private final List<TimedLine> timedLines = new ArrayList<>();
    private long displayedSeconds = -1;
    private boolean invalidHandled;

    GraveHologramCountdown(long despawnAtMillis) {
        this(despawnAtMillis, null, System::currentTimeMillis);
    }

    GraveHologramCountdown(long despawnAtMillis, Runnable onInvalidHologram) {
        this(despawnAtMillis, onInvalidHologram, System::currentTimeMillis);
    }

    GraveHologramCountdown(long despawnAtMillis, Runnable onInvalidHologram, LongSupplier clockMillis) {
        this.despawnAtMillis = despawnAtMillis;
        this.onInvalidHologram = onInvalidHologram;
        this.clockMillis = clockMillis != null ? clockMillis : System::currentTimeMillis;
    }

    static boolean isStandValid(ArmorStand stand) {
        return stand != null && stand.isValid() && !stand.isDead();
    }

    void addLine(ArmorStand stand, String template) {
        allStands.add(stand);
        if (template.contains(TIME_LEFT)) {
            timedLines.add(new TimedLine(stand, template));
        } else {
            stand.customName(MessageUtils.getColoredComponent(template));
        }
    }

    boolean hasTimedLines() {
        return !timedLines.isEmpty();
    }

    boolean hasInvalidStand() {
        for (ArmorStand stand : allStands) {
            if (!isStandValid(stand)) {
                return true;
            }
        }
        return false;
    }

    void initialize() {
        updateTimedLines();
    }

    @Override
    public void run() {
        if (hasInvalidStand()) {
            if (!invalidHandled && onInvalidHologram != null) {
                invalidHandled = true;
                onInvalidHologram.run();
            }
            return;
        }

        updateTimedLines();
    }

    private void updateTimedLines() {
        if (timedLines.isEmpty()) {
            return;
        }

        long seconds = Math.max((despawnAtMillis - clockMillis.getAsLong()) / 1000L, 0L);
        if (seconds == displayedSeconds) {
            return;
        }
        displayedSeconds = seconds;
        String time = seconds / 3600 + "h " + seconds % 3600 / 60 + "m " + seconds % 60 + "s";
        for (TimedLine line : timedLines) {
            if (isStandValid(line.stand())) {
                line.stand().customName(MessageUtils.getColoredComponent(line.template().replace(TIME_LEFT, time)));
            }
        }
    }

    private record TimedLine(ArmorStand stand, String template) {
    }
}
