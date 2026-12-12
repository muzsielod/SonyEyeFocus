package com.muzsielod.sonyeyefocus;
import android.graphics.Bitmap;
import android.graphics.PointF;
/** Conservative on-device paired-eye heuristic for pet faces in low-resolution preview frames. */
final class PetEyeDetector {
 private PetEyeDetector() {}
 static PointF findEyePair(Bitmap source) {
  if(source==null||source.isRecycled())return null;
  int w=source.getWidth(),h=source.getHeight(); if(w<64||h<48)return null;
  int step=Math.max(1,Math.max(w/192,h/144)),gw=w/step,gh=h/step;if(gw<48||gh<32)return null;
  int[][] l=new int[gh][gw],s=new int[gh][gw];
  for(int y=0;y<gh;y++)for(int x=0;x<gw;x++){int c=source.getPixel(x*step,y*step);l[y][x]=(((c>>16)&255)*77+((c>>8)&255)*150+(c&255)*29)>>8;}
  int best=0,bx=-1,by=-1,minGap=Math.max(5,gw/24),maxGap=Math.max(minGap+1,gw/3),gapStep=Math.max(1,gw/80);
  for(int y=4;y<gh/2;y++)for(int x=3;x<gw-3;x++){int ring=(l[y-2][x]+l[y+2][x]+l[y][x-2]+l[y][x+2])/4;int v=ring-l[y][x];if(l[y][x]<95&&v>12)s[y][x]=v;}
  for(int y=4;y<gh/2;y++)for(int x=3;x<gw-3;x++){if(s[y][x]<16)continue;for(int gap=minGap;gap<=maxGap;gap+=gapStep){int x2=x+gap;if(x2>=gw-3)break;if(s[y][x2]<16)continue;int dy=Math.abs(l[y-2][x]+l[y+2][x]-l[y-2][x2]-l[y+2][x2])/4;int v=s[y][x]+s[y][x2]+Math.max(0,24-dy)-Math.abs((x+x2)-gw)/5;if(v>best){best=v;bx=(x+x2)/2;by=y;}}}
  if(bx<0||best<44)return null;
  return new PointF(Math.max(-1000,Math.min(1000,bx*step*2000.0f/w-1000)),Math.max(-1000,Math.min(1000,by*step*2000.0f/h-1000)));
 }
}