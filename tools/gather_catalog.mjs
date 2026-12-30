// Build the offline, surface-only pickup directory from public map metadata.
// node tools/gather_catalog.mjs [directory containing official.json, labels.json, info.json]
import fs from "node:fs"
import path from "node:path"
const dir = process.argv[2] || "build/gather"
const read = name => JSON.parse(fs.readFileSync(path.join(dir, name + ".json"), "utf8")).data
const meta = read("info").info.detail_v2
const tree = read("labels").tree
const special = tree.find(x => x.name === "区域特产").children
const ingredients = tree.find(x => x.name === "背包/素材").children
const direct = new Set("鸟蛋 蘑菇 日落果 苹果 堇瓜 胡萝卜 白萝卜 竹笋 树莓 墩墩桃 枣椰 毗波耶 香辛果 莲蓬 海草 薄荷 星蕈 金鱼草 甜甜花 马尾 松茸 松果 须弥蔷薇 泡泡桔 久雨莲 汐藻 茉洁草 沉玉仙茗 颗粒果 烛伞蘑菇 烬芯花 澄晶实 红果果菇 宿影花 白灵果 夏槲果 风息花 红甜菜 冰星果 冰醋栗 雪球花 笼酸浆".split(" "))
const needsSkill = new Set("蒲公英籽 石珀 夜泊石 绯樱绣球 万相石 海露花 清水玉 琉鳞石 月落银".split(" "))
const labels = new Map([...special.filter(l => !needsSkill.has(l.name)), ...ingredients.filter(l => direct.has(l.name))].map(l => [l.id, l.name]))
const seen = new Set(), rows = [], tiles = new Set()
for (const p of read("official").point_list) {
  const name = labels.get(p.label_id)
  if (!name || p.icon_sign !== 0 || p.point_group || p.z_level !== 0 || p.display_state !== 1) continue
  const x = Math.round(p.x_pos * 10)/10, y = Math.round(p.y_pos * 10)/10
  if (!Number.isFinite(x+y)) throw Error("invalid coordinate")
  const id = [name,x,y].join(",")
  if (seen.has(id)) continue
  seen.add(id)
  rows.push([p.id,name,x,y])
  for (let dy of [-180,180]) for(let dx of [-180,180])
    tiles.add(Math.floor((x+dx+meta.origin[0])/1024)+"_"+Math.floor((y+dy+meta.origin[1])/1024))
}
if (rows.length<5000 || !rows.some(r=>r[1]==="风车菊"&&r[2]===500.5)) throw Error("unexpected map")
rows.sort((a,b)=>a[0]-b[0])
fs.writeFileSync("app/src/main/assets/map/gather_surface.csv", rows.map(r=>r.join(",")).join("\n")+"\n")
fs.writeFileSync(path.join(dir,"tiles.txt"),[...tiles].sort().join("\n"))
console.log(rows.length, "nodes", new Set(rows.map(x=>x[1])).size, "types",tiles.size,"tiles")
