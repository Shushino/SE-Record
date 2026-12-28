package com.shushino.serecord;

import java.io.*;
import de.sciss.jump3r.mp3.*;
import de.sciss.jump3r.mpg.Common;
import de.sciss.jump3r.mpg.Interface;
import de.sciss.jump3r.mpg.MPGLib;

/** Stream signed 48 kHz PCM16 through Jump3r without its desktop Java Sound wrapper. */
public final class Mp3Stream implements Closeable {
    private final Lame encoder = new Lame();
    private final LameGlobalFlags flags;
    private final int channels;
    private final int[] left = new int[4096], right = new int[4096];
    private final byte[] packets = new byte[16384];
    private final OutputStream stream;

    public Mp3Stream(File target, int count, int kbps) throws IOException {
        channels = count;
        BitStream bits = new BitStream();
        GainAnalysis gain = new GainAnalysis();
        Presets presets = new Presets();
        QuantizePVT tables = new QuantizePVT();
        Quantize quant = new Quantize();
        VBRTag tag = new VBRTag();
        Version version = new Version();
        ID3Tag id3 = new ID3Tag();
        Reservoir reservoir = new Reservoir();
        Takehiro huffman = new Takehiro();
        MPGLib mpg = new MPGLib();
        Interface decoder = new Interface();
        Common common = new Common();
        encoder.setModules(gain,bits,presets,tables,quant,tag,version,id3,mpg);
        bits.setModules(gain,mpg,version,tag);
        id3.setModules(bits,version);
        presets.setModules(encoder);
        quant.setModules(bits,reservoir,tables,huffman);
        tables.setModules(huffman,reservoir,encoder.enc.psy);
        reservoir.setModules(bits);
        huffman.setModules(tables);
        tag.setModules(encoder,bits,version);
        mpg.setModules(decoder,common);
        decoder.setModules(tag,common);
        flags = encoder.lame_init();
        flags.num_channels = channels;
        flags.in_samplerate = flags.out_samplerate = 48000;
        flags.mode = count == 1 ? MPEGMode.MONO : MPEGMode.JOINT_STEREO;
        flags.brate = kbps;
        flags.quality = 5;
        flags.bWriteVbrTag = false;
        flags.write_id3tag_automatic = false;
        if (encoder.lame_init_params(flags) < 0) throw new IOException("MP3 encoder unavailable");
        stream = new BufferedOutputStream(new FileOutputStream(target));
    }
    private void emit(int n) throws IOException {
        if (n < 0) throw new IOException("MP3 encoder error " + n);
        stream.write(packets,0,n);
    }
    public void write(byte[] pcm,int size) throws IOException {
        if (size % (2*channels) != 0) throw new IOException("Incomplete PCM frame");
        int cursor = 0;
        while (cursor < size) {
            int frames = Math.min(left.length,(size-cursor)/(2*channels));
            for (int i=0; i<frames; i++) {
                left[i] = ((pcm[cursor] & 255) << 16) | (pcm[cursor+1] << 24);
                cursor += 2;
                if (channels == 2) {
                    right[i] = ((pcm[cursor] & 255) << 16) | (pcm[cursor+1] << 24);
                    cursor += 2;
                } else right[i] = left[i];
            }
            emit(encoder.lame_encode_buffer_int(flags,left,right,frames,packets,0,packets.length));
        }
    }
    @Override public void close() throws IOException {
        try { emit(encoder.lame_encode_flush(flags,packets,0,packets.length)); }
        finally { encoder.lame_close(flags); stream.close(); }
    }
}
