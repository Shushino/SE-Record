"""Exercise SE Record's actual ring, meter and PCM conversion on JDK 21."""
from pathlib import Path
import os, subprocess, sys
root = Path(__file__).resolve().parents[1]
src = root / 'shellserver/src/com'
shell = src / 'jemcik/jemrec/shell'
out = root / 'build/route-check'
out.mkdir(parents=True, exist_ok=True)
jdk = Path(os.environ['JAVA_HOME']) / 'bin'
voip = (shell/'Voip.java').read_text(encoding='utf8')
ring = voip[voip.index('    static final class Pump implements'):].split('\n    }',1)[0] + '\n    }'
# Substitute hardware only. Use the production queue wait and wake-up paths.
code = '''package com.jemcik.jemrec.shell;
import java.nio.*;
import java.nio.file.*;
import java.util.Arrays;
import com.genymobile.scrcpy.audio.RemotePcm;
class HandoverTest {
    static final int SAMPLE_RATE = 48000;
    static class AudioRecord {
        int read(short[] b,int i,int n){throw new AssertionError();}
        void stop(){}
        void release(){}
    }
    static class Ln { static void w(String message){} }
    static class MicLevel { static double loudest(short[] a,int b,int c,int d){return 0;} }
    static long now(){return System.nanoTime()/1000;}
''' + ring + '''
    public static void main(String[] args) throws Exception {
        Pump pump = new Pump("test",new AudioRecord(),2);
        short[] dst = new short[4];
        short[] frames = {-12, 19, 4, -32768};
        pump.put(frames,2);
        assert !pump.take(dst,4,false,now());
        assert Arrays.equals(dst,new short[]{-12,19,0,0});
        new Thread(()->{
            try { Thread.sleep(8); } catch (InterruptedException ex) { throw new AssertionError(ex); }
            pump.put(frames,4);
        }).start();
        assert pump.take(dst,4,false,now()+500000);
        assert Arrays.equals(dst,frames);
        long before = now();
        assert !pump.take(dst,4,true,before+20000);
        assert now()-before < 500000;
        pump.halt();
        assert !pump.take(dst,4,false,now()+500000);
        assert Arrays.equals(dst,new short[4]);
        SessionLevels levels = new SessionLevels();
        levels.accept(frames,2,1500);
        assert levels.poll().equals("1500 1500 32768 12");
        levels.accept(new short[]{10000,0},1,2200);
        assert levels.poll().equals("2200 1500 0 10000");
        assert levels.poll().equals("2200 1500 0 0");
        ByteBuffer buf=ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        for(short sample:frames) buf.putShort(sample);
        assert RemotePcm.compact(buf,4,8)==4;
        assert buf.getShort(4)==19 && buf.getShort(6)==-32768;
        try {RemotePcm.compact(buf,0,7);throw new AssertionError();}
        catch(IllegalArgumentException expected){}
        System.out.println("PASS queue deadline, late delivery, partial blocks, stop, levels, mono packing");
        if(args.length>0) {
            byte[] input=Files.readAllBytes(Path.of(args[0]));
            ByteBuffer data=ByteBuffer.wrap(input);
            int bytes=RemotePcm.compact(data,0,input.length);
            Files.write(Path.of(args[1]),Arrays.copyOf(input,bytes));
        }
    }
}'''
(out/'HandoverTest.java').write_text(code,encoding='utf8')
subprocess.run([jdk/'javac','-encoding','UTF-8','-d',out,out/'HandoverTest.java',
                shell/'SessionLevels.java',src/'genymobile/scrcpy/audio/RemotePcm.java'],check=True)
subprocess.run([jdk/'java','-ea','-cp',out,'com.jemcik.jemrec.shell.HandoverTest',*sys.argv[1:]],check=True,timeout=15)
