"""双WiFi 版本适配器（规范 v0.3.1，五操作纯函数）。

版本语义：
  稳定基线 baseline = 1.NN（与 module.prop 的 v1.NN 对齐，NN 为十进制）
  正式版 release   = 1.NN           （同基线只有一个正式版）
  测试版 dev       = 1.NN-dev.M     （基线上追加预发布标识）
  versionCode      = NN + 100，由 lib/context.sh 从版本解析，不在此处写死

基线存 version-state/baseline.json；两通道游标只存 dev_seq/rel_seq。
四约束：next 就地推进本通道序号、不改 baseline；compare 全序（基线→通道→序号，
dev < release）；bump 推进基线；序号溢出显式抛错，不静默跨越基线。
"""
import re

PAT = re.compile(r"^1\.(\d+)(?:-dev\.(\d+))?$")
MAX_SEQ = 9999  # 显式溢出边界：序号再大 versionCode 会与后续基线冲突，拒绝而非跨基线


class Adapter:
    def resolve(self, v):
        m = PAT.match(v or "")
        if not m:
            return None
        return {"baseline": "1." + m.group(1),
                "channel": "dev" if m.group(2) else "release",
                "seq": int(m.group(2) or 0)}

    def validate(self, v):
        return PAT.match(v or "") is not None

    def next(self, channel, cursor):
        base = cursor.get("baseline")
        if not isinstance(base, str) or not PAT.match(base):
            raise ValueError("游标基线非法: %r" % base)
        if channel == "dev":
            seq = int(cursor.get("dev_seq", 0)) + 1
            if seq > MAX_SEQ:
                raise ValueError("dev 序号溢出(%d > %d)" % (seq, MAX_SEQ))
            cursor["dev_seq"] = seq
            return "%s-dev.%d" % (base, seq)
        if channel == "release":
            seq = int(cursor.get("rel_seq", 0)) + 1
            if seq > MAX_SEQ:
                raise ValueError("release 序号溢出(%d > %d)" % (seq, MAX_SEQ))
            cursor["rel_seq"] = seq
            # 同基线只有一个正式版：release 版本即当前基线，不因序号改变
            return base
        raise ValueError("未知通道: %s" % channel)

    def bump(self, baseline):
        m = PAT.match(baseline or "")
        if not m:
            raise ValueError("非法基线: %r" % baseline)
        new = "1.%d" % (int(m.group(1)) + 1)
        if PAT.match(new) is None or new == baseline:
            raise ValueError("bump 未产生新基线")
        return new

    def compare(self, a, b):
        ra, rb = self.resolve(a), self.resolve(b)
        if ra is None or rb is None:
            raise ValueError("无法比较: %s, %s" % (a, b))
        ka = (int(ra["baseline"].split(".")[1]),
              0 if ra["channel"] == "dev" else 1, ra["seq"])
        kb = (int(rb["baseline"].split(".")[1]),
              0 if rb["channel"] == "dev" else 1, rb["seq"])
        return (ka > kb) - (ka < kb)
