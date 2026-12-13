package cc.starsector.server.runtime;

import java.io.IOException;
import java.util.Arrays;

/**
 * The autofire-follow block of a PINT v8 pilot-intent frame: the seat kit's OWN autofire choice, one
 * row a targeted gun (which body the gun holds, and whether it is firing), sent up so the server's gun
 * FOLLOWS that choice instead of deciding a second time. The mode's switch is
 * {@link WireKnob#AUTOFIRE_FOLLOW}. WHY: one gun decided by two engines split on the pick (the same
 * missile on only about 58 % of gun-ticks), and every split shot is a hit the kit shows and the server
 * never dealt.
 *
 * <p>Wire shape (inside the frame's CRC): {@code u8 afHead} then {@code count} rows of {@link #ROW_BYTES}.
 * {@code afHead}: bit 7 = a block is present, bits 0-4 = its row count ({@code 0..}{@link #MAX_ROWS}),
 * bits 5-6 zero; bit 7 clear = the whole byte is 0 (no block: the server keeps what it holds). A present
 * block with zero rows says "every gun: no target". Row = {@code u8 mount} (the index into the ship's
 * all-weapons list; strictly ascending across rows) | {@code u8 kf} (bits 0-1 = kind: {@link #KIND_SHIP},
 * {@link #KIND_MISSILE}, {@link #KIND_MISSILE_UNKNOWN}; 0 is never sent; bit 2 = {@link #KF_FIRE};
 * bits 3-7 zero) | {@code i32 id} (the target's wire id: {@code > 0} for the first two kinds,
 * {@code == 0} for the unknown-missile kind; a sender whose id does not fit a positive i32 sends the
 * unknown kind, never a truncation).
 *
 * <p>{@link #MAX_ROWS} = 30 is the match record's bound, not a taste: a v8 frame is 75 bytes + the rows,
 * and the record stores a taken frame's length in one byte (75 + 6 x 30 = 255). The sender truncates to
 * the first 30 targeted guns by mount; a head naming 31 is refused.
 *
 * <p>This type OWNS the canonical-form check: {@link #canonicalError} reads the bytes in place and
 * allocates nothing (the wire door runs it on every datagram, and inbound frames have no rate bound);
 * {@link #decode} and {@link #of} refuse exactly what it refuses. Immutable. Shared by BOTH JVMs (folded
 * into the kit jar): no I/O beyond {@link IOException}, no reflection.
 */
public final class AutofireFollowBlock {

    /** The most rows a block carries (see the class note: the record's one-byte frame length). */
    public static final int MAX_ROWS = 30;
    /** One row: u8 mount, u8 kind + fire, i32 id. */
    public static final int ROW_BYTES = 6;
    /** The longest encoded block: the head byte + {@link #MAX_ROWS} rows. */
    public static final int MAX_BLOCK_BYTES = 1 + MAX_ROWS * ROW_BYTES;

    /** {@code afHead} bit 7: a block is present. */
    public static final int HEAD_PRESENT = 0x80;
    /** {@code afHead} bits 0-4: the row count. */
    public static final int HEAD_COUNT_MASK = 0x1F;
    /** {@code afHead} bits 5-6: always zero. */
    public static final int HEAD_RESERVED_MASK = 0x60;

    /** Row kind: the gun holds a ship or a fighter; {@code id} is its wire id. */
    public static final int KIND_SHIP = 1;
    /** Row kind: the gun holds a missile; {@code id} is its wire id. */
    public static final int KIND_MISSILE = 2;
    /** Row kind: the gun holds a missile whose wire id the sender does not know; {@code id} is 0. */
    public static final int KIND_MISSILE_UNKNOWN = 3;
    /** {@code kf} bits 0-1: the row kind. */
    public static final int KF_KIND_MASK = 0x03;
    /** {@code kf} bit 2: the gun is firing. */
    public static final int KF_FIRE = 0x04;

    private static final int[] NO_INTS = new int[0];

    /** No block (the {@code afHead} byte 0): the receiver keeps whatever it holds. */
    public static final AutofireFollowBlock NONE = new AutofireFollowBlock(false, NO_INTS, NO_INTS, NO_INTS);
    private static final AutofireFollowBlock EMPTY = new AutofireFollowBlock(true, NO_INTS, NO_INTS, NO_INTS);

    private final boolean present;
    private final int[] mounts;
    private final int[] kindFire;
    private final int[] ids;

    private AutofireFollowBlock(boolean present, int[] mounts, int[] kindFire, int[] ids) {
        this.present = present;
        this.mounts = mounts;
        this.kindFire = kindFire;
        this.ids = ids;
    }

    /**
     * A PRESENT block of these rows (three parallel arrays, copied). Value domains: {@code mounts}
     * {@code 0..255} strictly ascending; {@code kindFire} = a kind {@code 1..3}, optionally OR-ed with
     * {@link #KF_FIRE}; {@code ids} {@code > 0}, or {@code 0} for {@link #KIND_MISSILE_UNKNOWN}; at most
     * {@link #MAX_ROWS} rows. THROWS {@link IllegalArgumentException} on anything else: a caller
     * truncates before it calls.
     */
    public static AutofireFollowBlock of(int[] mounts, int[] kindFire, int[] ids) {
        if (mounts == null || kindFire == null || ids == null
                || mounts.length != kindFire.length || mounts.length != ids.length) {
            throw new IllegalArgumentException("af_shape");
        }
        if (mounts.length > MAX_ROWS) {
            throw new IllegalArgumentException("af_count " + mounts.length);
        }
        if (mounts.length == 0) {
            return EMPTY;
        }
        int prev = -1;
        for (int i = 0; i < mounts.length; i++) {
            String err = rowError(prev, mounts[i], kindFire[i], ids[i]);
            if (err != null) {
                throw new IllegalArgumentException(err + " row " + i);
            }
            prev = mounts[i];
        }
        return new AutofireFollowBlock(true, mounts.clone(), kindFire.clone(), ids.clone());
    }

    /** The one row law {@link #of} and {@link #canonicalError} share; null = a canonical row. */
    private static String rowError(int prevMount, int mount, int kf, int id) {
        if (mount < 0 || mount > 0xFF) {
            return "af_mount";
        }
        if (mount <= prevMount) {
            return "af_mount_order";
        }
        if ((kf & ~(KF_KIND_MASK | KF_FIRE)) != 0) {
            return "af_kf_reserved";
        }
        int kind = kf & KF_KIND_MASK;
        if (kind == 0) {
            return "af_kind";
        }
        if (kind == KIND_MISSILE_UNKNOWN ? id != 0 : id <= 0) {
            return "af_id";
        }
        return null;
    }

    /** Whether a block is present ({@link #NONE} is the one instance that is not). */
    public boolean present() {
        return present;
    }

    /** The row count, {@code 0..}{@link #MAX_ROWS}. */
    public int count() {
        return mounts.length;
    }

    /** Row {@code row}'s mount index, {@code 0..255}. */
    public int mount(int row) {
        return mounts[row];
    }

    /** Row {@code row}'s kind: {@link #KIND_SHIP}, {@link #KIND_MISSILE} or {@link #KIND_MISSILE_UNKNOWN}. */
    public int kind(int row) {
        return kindFire[row] & KF_KIND_MASK;
    }

    /** Whether row {@code row}'s gun is firing. */
    public boolean fire(int row) {
        return (kindFire[row] & KF_FIRE) != 0;
    }

    /** Row {@code row}'s target wire id ({@code 0} only for {@link #KIND_MISSILE_UNKNOWN}). */
    public int id(int row) {
        return ids[row];
    }

    /** The row naming {@code mount}, or {@code -1}: that gun holds no target (rows are sorted by mount). */
    public int rowIndexOfMount(int mount) {
        int at = Arrays.binarySearch(mounts, mount);
        return at >= 0 ? at : -1;
    }

    /** The encoded length in bytes: the head byte + the rows ({@code 1} for {@link #NONE}). */
    public int encodedLength() {
        return 1 + ROW_BYTES * mounts.length;
    }

    /** Writes the block at {@code off}; returns the offset past it. */
    public int encodeInto(byte[] buf, int off) {
        off = WireByteOps.putByte(buf, off, present ? (HEAD_PRESENT | mounts.length) : 0);
        for (int i = 0; i < mounts.length; i++) {
            off = WireByteOps.putByte(buf, off, mounts[i]);
            off = WireByteOps.putByte(buf, off, kindFire[i]);
            off = WireByteOps.putInt(buf, off, ids[i]);
        }
        return off;
    }

    /**
     * The whole block's length for this head byte ({@code 0..255}), or {@code -1} when the head is not
     * canonical (bit 7 clear with any other bit set; a reserved bit; a count past {@link #MAX_ROWS}). A
     * frame decoder peeks the head through this to learn the frame's width before it reads a row.
     */
    public static int blockLengthForHead(int afHead) {
        if ((afHead & ~0xFF) != 0) {
            return -1;
        }
        if ((afHead & HEAD_PRESENT) == 0) {
            return afHead == 0 ? 1 : -1;
        }
        if ((afHead & HEAD_RESERVED_MASK) != 0) {
            return -1;
        }
        int count = afHead & HEAD_COUNT_MASK;
        return count > MAX_ROWS ? -1 : 1 + ROW_BYTES * count;
    }

    /**
     * The canonical-form check, IN PLACE: null when {@code buf[off .. off + len)} is exactly one
     * canonical block, else a short constant reason token. Allocates nothing on either path.
     */
    public static String canonicalError(byte[] buf, int off, int len) {
        if (buf == null || off < 0 || len < 1 || off > buf.length - len) {
            return "af_bounds";
        }
        int expected = blockLengthForHead(buf[off] & 0xFF);
        if (expected < 0) {
            return "af_head";
        }
        if (expected != len) {
            return "af_length";
        }
        int prev = -1;
        for (int p = off + 1; p < off + len; p += ROW_BYTES) {
            int mount = buf[p] & 0xFF;
            String err = rowError(prev, mount, buf[p + 1] & 0xFF, WireByteOps.getInt(buf, p + 2));
            if (err != null) {
                return err;
            }
            prev = mount;
        }
        return null;
    }

    /** Decodes one block; THROWS {@link IOException} naming {@link #canonicalError}'s token otherwise. */
    public static AutofireFollowBlock decode(byte[] buf, int off, int len) throws IOException {
        String err = canonicalError(buf, off, len);
        if (err != null) {
            throw new IOException("autofire follow block: " + err);
        }
        int head = buf[off] & 0xFF;
        if (head == 0) {
            return NONE;
        }
        int count = head & HEAD_COUNT_MASK;
        if (count == 0) {
            return EMPTY;
        }
        int[] m = new int[count];
        int[] kf = new int[count];
        int[] id = new int[count];
        int p = off + 1;
        for (int i = 0; i < count; i++, p += ROW_BYTES) {
            m[i] = buf[p] & 0xFF;
            kf[i] = buf[p + 1] & 0xFF;
            id[i] = WireByteOps.getInt(buf, p + 2);
        }
        return new AutofireFollowBlock(true, m, kf, id);
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof AutofireFollowBlock)) {
            return false;
        }
        AutofireFollowBlock b = (AutofireFollowBlock) o;
        return present == b.present && Arrays.equals(mounts, b.mounts)
                && Arrays.equals(kindFire, b.kindFire) && Arrays.equals(ids, b.ids);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * Boolean.hashCode(present) + Arrays.hashCode(mounts))
                + Arrays.hashCode(kindFire)) + Arrays.hashCode(ids);
    }

    @Override
    public String toString() {
        if (!present) {
            return "af[none]";
        }
        StringBuilder sb = new StringBuilder("af[").append(mounts.length);
        for (int i = 0; i < mounts.length; i++) {
            sb.append(' ').append(mounts[i]).append(':').append(kind(i)).append(fire(i) ? "F" : "-")
                    .append(':').append(ids[i]);
        }
        return sb.append(']').toString();
    }
}
