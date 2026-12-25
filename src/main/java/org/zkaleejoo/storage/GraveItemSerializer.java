package org.zkaleejoo.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

public final class GraveItemSerializer {

    private static final int MAGIC = 0x4D474954; // "MGIT"
    private static final byte FORMAT_VERSION = 1;
    private static final int MAX_ITEM_COUNT = 10_000;
    private static final int MAX_SINGLE_ITEM_BYTES = 10 * 1024 * 1024;

    private GraveItemSerializer() {
    }

    public static byte[] serialize(List<ItemStack> items) {
        List<ItemStack> validItems = new ArrayList<>();
        if (items != null) {
            for (ItemStack item : items) {
                if (item != null && item.getType() != Material.AIR && item.getAmount() > 0) {
                    validItems.add(item);
                }
            }
        }
        return serializeEntries(validItems, ItemStack::serializeAsBytes);
    }

    public static List<ItemStack> deserialize(byte[] data, Logger logger) {
        Consumer<String> warningConsumer = logger != null ? logger::warning : ignored -> {
        };
        List<ItemStack> raw = deserializeEntries(data, ItemStack::deserializeBytes, warningConsumer);
        List<ItemStack> result = new ArrayList<>(raw.size());
        for (ItemStack item : raw) {
            if (item != null && item.getType() != Material.AIR && item.getAmount() > 0) {
                result.add(item);
            }
        }
        return result;
    }

    static <T> byte[] serializeEntries(List<T> items, Function<T, byte[]> itemSerializer) {
        List<byte[]> serialized = new ArrayList<>();
        if (items != null) {
            for (T item : items) {
                if (item == null) {
                    continue;
                }
                byte[] bytes = itemSerializer.apply(item);
                if (bytes != null && bytes.length > 0) {
                    serialized.add(bytes);
                }
            }
        }

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
                DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(MAGIC);
            out.writeByte(FORMAT_VERSION);
            out.writeInt(serialized.size());
            for (byte[] entry : serialized) {
                out.writeInt(entry.length);
                out.write(entry);
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to serialize grave items", ex);
        }
    }

    static <T> List<T> deserializeEntries(
            byte[] data,
            Function<byte[], T> itemDeserializer,
            Consumer<String> warningConsumer) {
        if (data == null || data.length == 0) {
            return List.of();
        }

        List<T> items = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            int magic = in.readInt();
            if (magic != MAGIC) {
                warningConsumer.accept("Skipping grave items blob with invalid header magic.");
                return List.of();
            }

            byte version = in.readByte();
            if (version != FORMAT_VERSION) {
                warningConsumer.accept("Skipping grave items blob with unsupported format version: " + version);
                return List.of();
            }

            int count = in.readInt();
            if (count < 0 || count > MAX_ITEM_COUNT) {
                warningConsumer.accept("Skipping grave items blob with invalid item count: " + count);
                return List.of();
            }

            for (int index = 0; index < count; index++) {
                int length = in.readInt();
                if (length < 0 || length > MAX_SINGLE_ITEM_BYTES) {
                    warningConsumer.accept("Stopping grave items deserialization due to invalid entry length: "
                            + length + " at index " + index);
                    break;
                }

                byte[] entryBytes = new byte[length];
                in.readFully(entryBytes);

                try {
                    T item = itemDeserializer.apply(entryBytes);
                    if (item != null) {
                        items.add(item);
                    }
                } catch (Exception ex) {
                    warningConsumer.accept("Skipped corrupted item #" + index + " while loading grave: "
                            + ex.getMessage());
                }
            }
        } catch (EOFException ex) {
            warningConsumer.accept("Encountered truncated grave items blob; recovered " + items.size() + " item(s).");
        } catch (IOException ex) {
            warningConsumer.accept("Failed reading grave items blob: " + ex.getMessage());
        }

        return items;
    }
}
