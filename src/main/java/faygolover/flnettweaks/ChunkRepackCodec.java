package faygolover.flnettweaks;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/** Кодек перепаковки блоков чанка (формат — в {@link ChunkRepack}). Только Netty, без классов игры: проверяется отдельно. */
public final class ChunkRepackCodec {
    private ChunkRepackCodec() {}

    static final int VERSION = 1;
    private static final int BLOCKS = 4096;


    /** Ванильное тело → наше. null — пакет не похож на ожидаемый (тогда ваниль). */
    public static ByteBuf encode(ByteBuf in) {
        ByteBuf src = in.duplicate();
        ByteBuf out = Unpooled.buffer(src.readableBytes() + (src.readableBytes() >> 1));
        try {
            out.writeByte(VERSION);
            out.writeBytes(src, 8);
            int h = src.readerIndex();
            skipNbt(src);
            out.writeBytes(src, h, src.readerIndex() - h);
            int len = readVarInt(src);
            if (len < 0 || len > src.readableBytes()) throw new IllegalStateException("секции: длина " + len);
            ByteBuf secs = src.readSlice(len);
            ByteBuf t = Unpooled.buffer(len + (len >> 1));
            try {
                while (secs.isReadable()) {
                    t.writeShort(secs.readShort());
                    int bits = secs.readUnsignedByte();
                    t.writeByte(bits);
                    if (bits == 0) {
                        writeVarInt(t, readVarInt(secs));
                        copyLongs(secs, t);
                    } else if (bits <= 8) {
                        copyPalette(secs, t);
                        int n = readVarInt(secs);
                        int per = 64 / bits;
                        if (n == (BLOCKS + per - 1) / per && secs.readableBytes() >= n * 8) {
                            t.writeByte(1);
                            unpack(secs, n, bits, t);
                        } else {
                            t.writeByte(0);
                            writeVarInt(t, n);
                            copyN(secs, t, n);
                        }
                    } else {
                        copyLongs(secs, t);
                    }
                    copyBiomes(secs, t);
                }
                writeVarInt(out, t.readableBytes());
                out.writeBytes(t);
            } finally {
                t.release();
            }
            out.writeBytes(src);
            return out;
        } catch (RuntimeException e) {
            out.release();
            return null;
        }
    }

    /** Наше тело → ванильное (те же байты, что записал сервер). */
    public static ByteBuf decode(ByteBuf src) {
        int v = src.readUnsignedByte();
        if (v != VERSION) throw new IllegalStateException("flnettweaks: неизвестная версия перепаковки чанка " + v + " — обновите мод");
        ByteBuf out = Unpooled.buffer(src.readableBytes());
        try {
            out.writeBytes(src, 8);
            int h = src.readerIndex();
            skipNbt(src);
            out.writeBytes(src, h, src.readerIndex() - h);
            int len = readVarInt(src);
            ByteBuf secs = src.readSlice(len);
            ByteBuf t = Unpooled.buffer(len);
            try {
                while (secs.isReadable()) {
                    t.writeShort(secs.readShort());
                    int bits = secs.readUnsignedByte();
                    t.writeByte(bits);
                    if (bits == 0) {
                        writeVarInt(t, readVarInt(secs));
                        copyLongs(secs, t);
                    } else if (bits <= 8) {
                        copyPalette(secs, t);
                        int mode = secs.readUnsignedByte();
                        if (mode == 1) {
                            int per = 64 / bits;
                            int n = (BLOCKS + per - 1) / per;
                            writeVarInt(t, n);
                            pack(secs, n, bits, t);
                        } else {
                            copyLongs(secs, t);
                        }
                    } else {
                        copyLongs(secs, t);
                    }
                    copyBiomes(secs, t);
                }
                writeVarInt(out, t.readableBytes());
                out.writeBytes(t);
            } finally {
                t.release();
            }
            out.writeBytes(src);
            return out;
        } catch (RuntimeException e) {
            out.release();
            throw e;
        }
    }

    private static void unpack(ByteBuf in, int n, int bits, ByteBuf out) {
        int per = 64 / bits;
        long mask = (1L << bits) - 1;
        int left = BLOCKS;
        for (int i = 0; i < n; i++) {
            long l = in.readLong();
            for (int j = 0; j < per && left > 0; j++, left--) {
                out.writeByte((int) (l & mask));
                l >>>= bits;
            }
        }
    }

    private static void pack(ByteBuf in, int n, int bits, ByteBuf out) {
        int per = 64 / bits;
        int left = BLOCKS;
        for (int i = 0; i < n; i++) {
            long l = 0;
            for (int j = 0; j < per && left > 0; j++, left--) l |= (long) in.readUnsignedByte() << (j * bits);
            out.writeLong(l);
        }
    }

    /** Биомы: 0 бит — одно значение, 1..3 — палитра, иначе глобальные номера (как PalettedContainer.Strategy.SECTION_BIOMES). */
    private static void copyBiomes(ByteBuf in, ByteBuf out) {
        int bits = in.readUnsignedByte();
        out.writeByte(bits);
        if (bits == 0) writeVarInt(out, readVarInt(in));
        else if (bits <= 3) copyPalette(in, out);
        copyLongs(in, out);
    }

    private static void copyPalette(ByteBuf in, ByteBuf out) {
        int n = readVarInt(in);
        if (n < 0 || n > BLOCKS) throw new IllegalStateException("палитра " + n);
        writeVarInt(out, n);
        for (int i = 0; i < n; i++) writeVarInt(out, readVarInt(in));
    }

    private static void copyLongs(ByteBuf in, ByteBuf out) {
        int n = readVarInt(in);
        writeVarInt(out, n);
        copyN(in, out, n);
    }

    private static void copyN(ByteBuf in, ByteBuf out, int longs) {
        if (longs < 0 || longs > in.readableBytes() / 8) throw new IllegalStateException("long[] " + longs);
        out.writeBytes(in, longs * 8);
    }

    static int readVarInt(ByteBuf b) {
        int v = 0, s = 0;
        while (true) {
            byte x = b.readByte();
            v |= (x & 0x7F) << s;
            if ((x & 0x80) == 0) return v;
            s += 7;
            if (s > 28) throw new IllegalStateException("varint");
        }
    }

    static void writeVarInt(ByteBuf b, int v) {
        while ((v & ~0x7F) != 0) {
            b.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        b.writeByte(v);
    }

    /** Пропуск безымянного корня NBT, как его пишет FriendlyByteBuf.writeNbt в 1.20.1 (тип, пустое имя, тело; 0 — null). */
    static void skipNbt(ByteBuf b) {
        int type = b.readUnsignedByte();
        if (type == 0) return;
        b.skipBytes(b.readUnsignedShort());
        skipPayload(b, type, 0);
    }

    private static void skipPayload(ByteBuf b, int type, int depth) {
        if (depth > 512) throw new IllegalStateException("NBT глубже 512");
        switch (type) {
            case 1 -> b.skipBytes(1);
            case 2 -> b.skipBytes(2);
            case 3, 5 -> b.skipBytes(4);
            case 4, 6 -> b.skipBytes(8);
            case 7 -> b.skipBytes(len(b, 1));
            case 8 -> b.skipBytes(b.readUnsignedShort());
            case 9 -> {
                int et = b.readUnsignedByte();
                int n = b.readInt();
                for (int i = 0; i < n; i++) skipPayload(b, et, depth + 1);
            }
            case 10 -> {
                while (true) {
                    int t = b.readUnsignedByte();
                    if (t == 0) break;
                    b.skipBytes(b.readUnsignedShort());
                    skipPayload(b, t, depth + 1);
                }
            }
            case 11 -> b.skipBytes(len(b, 4));
            case 12 -> b.skipBytes(len(b, 8));
            default -> throw new IllegalStateException("NBT тип " + type);
        }
    }

    private static int len(ByteBuf b, int unit) {
        int n = b.readInt();
        if (n < 0 || (long) n * unit > b.readableBytes()) throw new IllegalStateException("NBT длина " + n);
        return n * unit;
    }
}
