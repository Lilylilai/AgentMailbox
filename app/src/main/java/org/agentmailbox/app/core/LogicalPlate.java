package org.agentmailbox.app.core;

/** Lossless logical copy for future re-confirmation, including non-byte-aligned offsets. */
public final class LogicalPlate {
    private LogicalPlate() {}
    public static byte[] extract(Raster r) {
        int w=r.width();
        if(w<384) throw new IllegalArgumentException("BAD_WIDTH");
        byte[] in=r.packed(), out=new byte[48*r.rows()];
        for(int y=0;y<r.rows();y++) for(int x=0;x<384;x++) {
            int p=y*w+(w-384)/2+x;
            if((in[p/8] & (128 >>> (p%8)))!=0) out[y*48+x/8]|=(byte)(128 >>> (x%8));
        }
        return out;
    }
}
