package net.pilgrim.sip.rtp.codec;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AMR-NB codec using Java 25 FFM and libopencore-amrnb.
 */
public final class AmrNbCodec implements RtpCodec {

    private final int payloadType;
    private final int mode;
    private final Arena arena;
    private final MemorySegment encoderState;
    private final MemorySegment decoderState;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private static final boolean NATIVE_AVAILABLE;
    private static final MethodHandle MH_E_INIT;
    private static final MethodHandle MH_E_ENCODE;
    private static final MethodHandle MH_E_EXIT;
    private static final MethodHandle MH_D_INIT;
    private static final MethodHandle MH_D_DECODE;
    private static final MethodHandle MH_D_EXIT;

    static {
        boolean available = false;
        MethodHandle eInit = null, eEncode = null, eExit = null;
        MethodHandle dInit = null, dDecode = null, dExit = null;
        method: {
            try {
                SymbolLookup lookup;
                try {
                    lookup = Linker.nativeLinker().defaultLookup();
                } catch (Throwable t) {
                    break method;
                }
                
                var symEInit = lookup.find("Encoder_Interface_init");
                var symEEncode = lookup.find("Encoder_Interface_Encode");
                var symEExit = lookup.find("Encoder_Interface_exit");
                var symDInit = lookup.find("Decoder_Interface_init");
                var symDDecode = lookup.find("Decoder_Interface_Decode");
                var symDExit = lookup.find("Decoder_Interface_exit");

                if (symEInit.isPresent() && symEEncode.isPresent() && symEExit.isPresent()
                        && symDInit.isPresent() && symDDecode.isPresent() && symDExit.isPresent()) {
                    Linker linker = Linker.nativeLinker();
                    eInit = linker.downcallHandle(symEInit.get(), FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                    eEncode = linker.downcallHandle(symEEncode.get(), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                    eExit = linker.downcallHandle(symEExit.get(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
                    
                    dInit = linker.downcallHandle(symDInit.get(), FunctionDescriptor.of(ValueLayout.ADDRESS));
                    dDecode = linker.downcallHandle(symDDecode.get(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                    dExit = linker.downcallHandle(symDExit.get(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

                    available = true;
                }
            } catch (Throwable ignored) {}
        }
        NATIVE_AVAILABLE = available;
        MH_E_INIT = eInit;
        MH_E_ENCODE = eEncode;
        MH_E_EXIT = eExit;
        MH_D_INIT = dInit;
        MH_D_DECODE = dDecode;
        MH_D_EXIT = dExit;
    }

    public static boolean isNativeAvailable() {
        return NATIVE_AVAILABLE;
    }

    public AmrNbCodec() {
        this(96, 7); // default payloadType 96, MR122 (7)
    }

    public AmrNbCodec(int payloadType, int mode) {
        if (!NATIVE_AVAILABLE) {
            throw new IllegalStateException("libopencore-amrnb native library not available");
        }
        this.payloadType = payloadType;
        this.mode = mode;
        this.arena = Arena.ofShared();
        try {
            this.encoderState = (MemorySegment) MH_E_INIT.invokeExact(0); // dtx = 0
            this.decoderState = (MemorySegment) MH_D_INIT.invokeExact();
        } catch (Throwable t) {
            arena.close();
            throw new RuntimeException("Failed to initialize AMR-NB codec handles", t);
        }
    }

    @Override
    public String name() {
        return "AMR";
    }

    @Override
    public int payloadType() {
        return payloadType;
    }

    @Override
    public int clockRate() {
        return 8000;
    }

    @Override
    public int sampleRate() {
        return 8000;
    }

    @Override
    public RtpCodec newInstance() {
        return new AmrNbCodec(payloadType, mode);
    }

    @Override
    public byte[] encodePcm16Le(byte[] pcm16Le) {
        Objects.requireNonNull(pcm16Le, "pcm16Le");
        if (closed.get()) {
            throw new IllegalStateException("Codec is closed");
        }
        try (Arena sliceArena = Arena.ofConfined()) {
            MemorySegment speechMem = sliceArena.allocateFrom(ValueLayout.JAVA_BYTE, pcm16Le);
            MemorySegment outMem = sliceArena.allocate(256);
            int encodedBytes = (int) MH_E_ENCODE.invokeExact(encoderState, mode, speechMem, outMem, 0);
            if (encodedBytes <= 0) {
                return new byte[0];
            }
            byte[] storageFrame = outMem.asSlice(0, encodedBytes).toArray(ValueLayout.JAVA_BYTE);
            return AmrRfc4867Framer.packOctetAligned(storageFrame);
        } catch (Throwable t) {
            throw new RuntimeException("Error encoding AMR-NB frame", t);
        }
    }

    @Override
    public byte[] decodeToPcm16Le(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (closed.get()) {
            throw new IllegalStateException("Codec is closed");
        }
        try (Arena sliceArena = Arena.ofConfined()) {
            byte[] storageFrame = AmrRfc4867Framer.unpackOctetAligned(payload);
            MemorySegment inMem = sliceArena.allocateFrom(ValueLayout.JAVA_BYTE, storageFrame);
            MemorySegment outMem = sliceArena.allocate(320);
            MH_D_DECODE.invokeExact(decoderState, inMem, outMem, 0);
            return outMem.toArray(ValueLayout.JAVA_BYTE);
        } catch (Throwable t) {
            throw new RuntimeException("Error decoding AMR-NB frame", t);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                if (MH_E_EXIT != null && encoderState != null) {
                    MH_E_EXIT.invokeExact(encoderState);
                }
                if (MH_D_EXIT != null && decoderState != null) {
                    MH_D_EXIT.invokeExact(decoderState);
                }
            } catch (Throwable ignored) {}
            try {
                arena.close();
            } catch (Throwable ignored) {}
        }
    }
}
