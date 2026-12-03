package io.github.watchsync;

import android.database.CharArrayBuffer;
import android.database.Cursor;
import android.database.CursorWrapper;
import android.telephony.SubscriptionManager;
import java.util.HashMap;
import java.util.Map;

/** Presents a Xiaomi SMS row using the column names the Samsung plugin asked for. */
final class SmsColumnCursor extends CursorWrapper {
    private final String[] asked;
    private final int[] columns;
    private final int subscriptionColumn;
    private final Map<String, Integer> index = new HashMap<>();

    SmsColumnCursor(Cursor source, String[] asked) {
        super(source);
        this.asked = asked.clone();
        columns = new int[asked.length];
        subscriptionColumn = source.getColumnIndex("sim_id");
        for (int i = 0; i < asked.length; i++) {
            String name = asked[i];
            columns[i] = name == null || NativeAlertPolicy.virtualValue(name, 0) != null
                ? -1 : source.getColumnIndex(name);
            index.putIfAbsent(name, i);
        }
    }

    @Override public int getColumnCount() {
        return asked.length;
    }

    @Override public String[] getColumnNames() {
        return asked.clone();
    }

    @Override public int getColumnIndex(String name) {
        Integer found = index.get(name);
        return found == null ? -1 : found;
    }

    @Override public int getColumnIndexOrThrow(String name) {
        int found = getColumnIndex(name);
        if (found < 0) throw new IllegalArgumentException(name);
        return found;
    }

    @Override public String getColumnName(int column) {
        return asked[column];
    }

    @Override public int getInt(int column) {
        return columns[column] >= 0 ? super.getInt(columns[column]) : number(column).intValue();
    }

    @Override public long getLong(int column) {
        return columns[column] >= 0 ? super.getLong(columns[column]) : number(column).longValue();
    }

    @Override public short getShort(int column) {
        return columns[column] >= 0 ? super.getShort(columns[column]) : number(column).shortValue();
    }

    @Override public float getFloat(int column) {
        return columns[column] >= 0 ? super.getFloat(columns[column]) : number(column).floatValue();
    }

    @Override public double getDouble(int column) {
        return columns[column] >= 0 ? super.getDouble(columns[column]) : number(column).doubleValue();
    }

    @Override public byte[] getBlob(int column) {
        return columns[column] >= 0 ? super.getBlob(columns[column]) : null;
    }

    @Override public String getString(int column) {
        if (columns[column] >= 0) return super.getString(columns[column]);
        Object value = virtualValue(column);
        return value == null ? null : value.toString();
    }

    @Override public boolean isNull(int column) {
        return getType(column) == FIELD_TYPE_NULL;
    }

    @Override public int getType(int column) {
        if (columns[column] >= 0) return super.getType(columns[column]);
        String name = asked[column];
        Object value = name == null ? null : NativeAlertPolicy.virtualValue(name, 0);
        if (value instanceof Integer) return FIELD_TYPE_INTEGER;
        return value == null ? FIELD_TYPE_NULL : FIELD_TYPE_STRING;
    }

    @Override public void copyStringToBuffer(int column, CharArrayBuffer buffer) {
        if (columns[column] >= 0) {
            super.copyStringToBuffer(columns[column], buffer);
            return;
        }
        String value = getString(column);
        buffer.sizeCopied = value == null ? 0 : value.length();
        if (buffer.sizeCopied == 0) return;
        if (buffer.data == null || buffer.data.length < buffer.sizeCopied) buffer.data = new char[buffer.sizeCopied];
        value.getChars(0, buffer.sizeCopied, buffer.data, 0);
    }

    private Number number(int column) {
        Object value = virtualValue(column);
        return value instanceof Number number ? number : 0;
    }

    private Object virtualValue(int column) {
        String name = asked[column];
        if (name == null) return null;
        int slot = 0;
        if ("sim_slot".equals(name) && subscriptionColumn >= 0 && !super.isNull(subscriptionColumn)) {
            slot = NativeAlertPolicy.slotIndex(super.getLong(subscriptionColumn), SubscriptionManager::getSlotIndex);
        }
        return NativeAlertPolicy.virtualValue(name, slot);
    }
}
