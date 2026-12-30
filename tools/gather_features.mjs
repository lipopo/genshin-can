// Offline map features for local NCC outside the original atlas. No colour data is displayed.
import fs from "node:fs"
import {execFileSync} from "node:child_process"
import {gzipSync} from "node:zlib"
const src = "build/gather", dst = "app/src/main/assets/map"
const origin = JSON.parse(fs.readFileSync(src+"/info.json")).data.info.detail_v2.origin
const decode = file => execFileSync("ffmpeg",["-v","error","-i",file,"-pix_fmt","rgb24","-f","rawvideo","-"],{maxBuffer:8000000})
const atlas = decode(dst+"/teyvat_minimap_atlas.jpg")
const files = fs.readFileSync(src+"/tiles.txt","utf8").trim().split(/\s+/)
const chunks = new Map()
let ne=0,err=0,skipped=0
for (const key of files) {
    const [col,row] = key.split("_").map(Number)
    const tx=col*1024-origin[0], ty=row*1024-origin[1]
    const data = decode(src+"/tiles/"+key+".webp")
    if (data.length!==256*256*3) throw Error("invalid tile: "+key)
    const out = Buffer.alloc(256*256*2)
    for(let i=0;i<65536;i++){
        const [r,g,b]=[data[i*3],data[i*3+1],data[i*3+2]]
        out.writeUInt16LE(((r>>3)<<11)|((g>>2)<<5)|(b>>3),i*2)
        const x=Math.round((tx+(i%256)*4+4600)/4), y=Math.round((ty+(i>>8)*4+1000)/4)
        if(x>=0&&x<1450&&y>=0&&y<1250){
            const j=(y*1450+x)*3
            err+=Math.abs(atlas[j]-r)+Math.abs(atlas[j+1]-g)+Math.abs(atlas[j+2]-b)
            ne+=3
        }
    }
    if(tx>=-4600&&ty>=-1000&&tx+1024<=1200&&ty+1024<=4000){skipped++;continue}
    chunks.set(key,gzipSync(out))
}
console.log("overlap MAE",err/ne, "channels",ne,"base tiles",skipped)
if(!ne || err/ne>18)throw Error("registration check failed")
const header=Buffer.alloc(12+chunks.size*8)
header.writeInt32LE(origin[0]);header.writeInt32LE(origin[1],4);header.writeInt32LE(chunks.size,8)
let k=12
for(const [key,data] of chunks){
    const [x,y]=key.split("_").map(Number)
    header.writeInt16LE(x,k); header.writeInt16LE(y,k+2);header.writeInt32LE(data.length,k+4);k+=8
}
fs.writeFileSync(dst+"/gather_tiles.bin",Buffer.concat([header,...chunks.values()]))
