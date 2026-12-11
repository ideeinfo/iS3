"""内置工程算子对已登记的输入资料执行确定性计算。"""

from collections import deque
import csv
from datetime import datetime, timedelta, timezone
import io
import math
import statistics


class InvalidInput(ValueError):
    """输入资料或算子参数无效。"""


def number(value):
    if isinstance(value, bool):
        raise InvalidInput("数值字段不能为布尔值")
    try:
        result = float(value)
    except (ValueError, TypeError):
        raise InvalidInput("输入包含空值或格式错误的数值") from None
    if not math.isfinite(result) or abs(result) > 1e12:
        raise InvalidInput("输入数值须有限且在计算范围内")
    return result


def integer(value, low, high):
    parsed = number(value)
    if parsed != int(parsed) or not low <= parsed <= high:
        raise InvalidInput(f"参数须为 {low} 到 {high} 之间的整数")
    return int(parsed)


def rows(body, required, limit):
    try:
        reader = csv.DictReader(io.StringIO(body.decode("utf-8-sig")), strict=True)
        if not reader.fieldnames or len(reader.fieldnames) != len(set(reader.fieldnames)):
            raise InvalidInput("CSV 表头缺失或重复")
        if not set(required).issubset(reader.fieldnames):
            raise InvalidInput("CSV 缺少必需列 " + ", ".join(required))
        result = []
        for row in reader:
            if len(result) >= limit or None in row or any(row[key] is None for key in required):
                raise InvalidInput("CSV 超过行数上限或列数与表头不一致")
            result.append(row)
        if not result:
            raise InvalidInput("CSV 中没有可计算的数据行")
        return result
    except (UnicodeDecodeError, csv.Error) as error:
        raise InvalidInput("请输入有效的 UTF-8 CSV 文件") from error


def timestamp(value):
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        raise InvalidInput("采样时间须使用 ISO 8601 格式") from None
    if parsed.tzinfo is None:
        raise InvalidInput("采样时间须携带时区")
    return parsed.astimezone(timezone.utc)


def forecast(data, params):
    horizon = integer(params.get("horizon", 12), 1, 72)
    threshold = number(params.get("outlierSigma", 3.5))
    if not 1 <= threshold <= 12:
        raise InvalidInput("离群阈值须在 1 到 12 之间")
    source = sorted((timestamp(row["sampledAt"]), number(row["value"]))
                    for row in rows(data, ("sampledAt", "value"), 5000))
    if len(source) < 4 or len({time for time, _ in source}) != len(source):
        raise InvalidInput("预测需要四条以上时间各异的观测")
    period = statistics.median((b[0] - a[0]).total_seconds() for a, b in zip(source, source[1:]))
    if not 1 <= period <= 604800:
        raise InvalidInput("采样间隔中位数须在 1 秒到 7 天之间")
    times = [(time - source[0][0]).total_seconds() / period for time, _ in source]
    increments = [(bv-av)/(bt-at) for at,bt,(_,av),(_,bv) in zip(times,times[1:],source,source[1:])]
    robust_slope = statistics.median(increments)
    bias = statistics.median(value - robust_slope * time for time, (_, value) in zip(times,source))
    residual = [abs(value - robust_slope * time - bias) for time, (_, value) in zip(times,source)]
    scale = max(1e-8, 1.4826 * statistics.median(residual))
    excluded = [deviation > threshold * scale for deviation in residual]
    training = [(time,value) for time,(_,value),skip in zip(times,source,excluded) if not skip]
    if len(training) < 3:
        raise InvalidInput("有效训练样本少于三条")
    center = statistics.fmean(x for x, _ in training)
    average = statistics.fmean(y for _, y in training)
    slope = sum((x-center)*(y-average) for x, y in training) / sum((x-center)**2 for x, _ in training)
    fitted = lambda x: average + slope*(x-center)
    rmse = math.sqrt(statistics.fmean((y-fitted(x))**2 for x, y in training))
    try:
        prediction = [{"sampledAt": (source[-1][0]+timedelta(seconds=period*i)).isoformat(),
                       "value": round(fitted(times[-1]+i), 8)} for i in range(1,horizon+1)]
    except OverflowError:
        raise InvalidInput("预测时段超出日期范围") from None
    return {
        "kind": "forecast", "unit": str(params.get("unit","m")),
        "metrics": {"sampleCount":len(source),"anomalies":sum(excluded),"sampleIntervalSeconds":period,
                    "trendPerInterval":round(slope,8),"rmse":round(rmse,8)},
        "observations": [{"sampledAt":time.isoformat(),"value":value,"excluded":flag}
                         for (time,value),flag in zip(source,excluded)],
        "prediction": prediction,
    }


def contours(grid, xs, ys, levels):
    features = []
    for level in levels:
        for j in range(len(ys)-1):
            for i in range(len(xs)-1):
                corners = [(xs[i],ys[j],grid[j][i]),(xs[i+1],ys[j],grid[j][i+1]),
                           (xs[i+1],ys[j+1],grid[j+1][i+1]),(xs[i],ys[j+1],grid[j+1][i])]
                crossing = []
                for (x,y,z),(u,v,w) in zip(corners, corners[1:]+corners[:1]):
                    if (z >= level) == (w >= level):
                        continue
                    fraction = (level-z)/(w-z)
                    crossing.append([round(x+(u-x)*fraction,8),round(y+(v-y)*fraction,8)])
                if len(crossing) == 4 and statistics.fmean(v[2] for v in corners) >= level:
                    crossing = crossing[1:] + crossing[:1]
                for start, end in zip(crossing[::2], crossing[1::2]):
                    if start != end:
                        features.append({"type":"Feature","properties":{"value":level},
                                         "geometry":{"type":"LineString","coordinates":[start,end]}})
                if len(features) > 15000:
                    raise InvalidInput("等值线过密，请降低网格分辨率或减少等值级数")
    return {"type":"FeatureCollection","features":features}


def interpolate(data, params):
    cells = integer(params.get("cells", 24),8,64)
    power = number(params.get("power", 2))
    if not 1 <= power <= 4:
        raise InvalidInput("反距离权重指数须在 1 到 4 之间")
    source = [(number(row["x"]),number(row["y"]),number(row["value"]))
              for row in rows(data,("x","y","value"),256)]
    if len(source) < 3 or len({(x,y) for x,y,_ in source}) != len(source):
        raise InvalidInput("插值至少需要三个位置不重复的测点")
    west,east = min(x for x, _, _ in source),max(x for x, _, _ in source)
    south,north = min(y for _, y, _ in source),max(y for _, y, _ in source)
    if east == west or north == south:
        raise InvalidInput("测点没有形成有效的平面范围")
    xs = [west+(east-west)*i/(cells-1) for i in range(cells)]
    ys = [south+(north-south)*j/(cells-1) for j in range(cells)]
    grid = []
    for y in ys:
        strip = []
        for x in xs:
            weights = [(math.hypot(x-u,y-v),value) for u,v,value in source]
            exact = min(weights)
            if exact[0] <= 1e-12:
                strip.append(exact[1])
                continue
            pairs = [((exact[0]/distance)**power,value) for distance,value in weights]
            strip.append(round(sum(weight*value for weight,value in pairs)/sum(weight for weight,_ in pairs),8))
        grid.append(strip)
    minimum,maximum = min(z for _,_,z in source),max(z for _,_,z in source)
    levels = sorted({number(level) for level in params.get("levels", [])})
    if not levels:
        levels = sorted({round(minimum+(maximum-minimum)*i/5, 8) for i in range(1,5) if maximum>minimum})
    if len(levels) > 12:
        raise InvalidInput("最多计算 12 个等值层级")
    return {"kind":"surface","unit":str(params.get("unit","m")),
            "metrics":{"sampleCount":len(source),"min":minimum,"max":maximum,"cells":cells*cells},
            "x":xs,"y":ys,"grid":grid,"contours":contours(grid,xs,ys,levels)}


def ascii_grid(data):
    try:
        lines = [line.split() for line in data.decode("utf-8-sig").splitlines() if line.strip()]
    except UnicodeDecodeError:
        raise InvalidInput("DEM 文件须采用可读的 ASCII Grid 编码") from None
    header = {}
    for parts in lines[:6]:
        if len(parts) != 2:
            raise InvalidInput("DEM 须使用包含六个头字段的 ESRI ASCII Grid")
        key, value = parts
        header[key.lower()] = number(value)
    try:
        height = integer(header["nrows"],2,160)
        width = integer(header["ncols"],2,160)
        size = header["cellsize"]
        west = header["xllcorner"] if "xllcorner" in header else header["xllcenter"]-size/2
        south = header["yllcorner"] if "yllcorner" in header else header["yllcenter"]-size/2
        nodata = header["nodata_value"]
        grid = [[number(cell) for cell in line] for line in lines[6:]]
        if size <= 0 or len(grid) != height or any(len(row) != width for row in grid):
            raise InvalidInput("DEM 行列数或栅格分辨率无效")
    except KeyError:
        raise InvalidInput("DEM 缺少栅格范围、分辨率或无数据值") from None
    return grid,west,south,size,nodata


def inundation(data, params):
    terrain,west,south,size,nodata = ascii_grid(data)
    height,width = len(terrain),len(terrain[0])
    seed_row = integer(params.get("sourceRow",0),0,height-1)
    seed_col = integer(params.get("sourceColumn",0),0,width-1)
    elevation = number(params.get("waterLevel"))
    rise = number(params.get("risePerStep",0))
    steps = integer(params.get("steps",1),1,72)
    if abs(rise) > 100 or terrain[seed_row][seed_col] == nodata:
        raise InvalidInput("水位变化量或入水点超出有效范围")
    summary = []
    depths = []
    for step in range(steps):
        level = elevation+step*rise
        flooded = set()
        if terrain[seed_row][seed_col] < level:
            pending = deque([(seed_row,seed_col)])
            flooded.add((seed_row,seed_col))
            while pending:
                i,j = pending.popleft()
                for r,c in ((i-1,j),(i+1,j),(i,j-1),(i,j+1)):
                    if 0 <= r < height and 0 <= c < width and (r,c) not in flooded and terrain[r][c]!=nodata and terrain[r][c]<level:
                        flooded.add((r,c))
                        pending.append((r,c))
        measured = [level-terrain[i][j] for i,j in flooded]
        summary.append({"step":step+1,"waterLevelM":level,"areaM2":len(flooded)*size**2,
                        "volumeM3":round(math.fsum(measured)*size**2,8),"maxDepthM":round(max(measured,default=0),8)})
        if step==steps-1:
            depths = [[None if value==nodata else round(level-value,8) if (i,j) in flooded else 0
                       for j,value in enumerate(row)] for i,row in enumerate(terrain)]
    metrics = dict(summary[-1])
    if params.get("targetGrade") is not None:
        grade = number(params["targetGrade"])
        heights = [value for row in terrain for value in row if value!=nodata]
        metrics["fillM3"] = round(math.fsum(max(grade-value,0) for value in heights)*size**2,8)
        metrics["cutM3"] = round(math.fsum(max(value-grade,0) for value in heights)*size**2,8)
    return {"kind":"inundation","unit":"m","metrics":metrics,"steps":summary,
            "grid":depths,"extent":[west,south,west+width*size,south+height*size],"cellSizeM":size}


def profile(data, params):
    source = sorted((number(row["station"]), row["pointId"], number(row["displacement"]),
                     number(row["baseline"]) if row.get("baseline") else 0)
                    for row in rows(data,("station","pointId","displacement"),1500))
    if len(source) < 2 or len({station for station, *_ in source}) != len(source):
        raise InvalidInput("结构剖面至少需要两个不重复的里程位置")
    values = []
    for station, point, displacement, baseline in source:
        if not point.strip() or len(point) > 128:
            raise InvalidInput("测点编号为空或过长")
        change = displacement-baseline
        previous = values[-1] if values else None
        slope = None if previous is None else (change-previous["change"])/(station-previous["station"])
        values.append({"station":station,"pointId":point,"displacement":displacement,"baseline":baseline,
                       "change":round(change,8),"slopePerM":None if slope is None else round(slope,8)})
    extremes = [value["change"] for value in values]
    return {"kind":"profile","unit":str(params.get("unit","mm")),
            "metrics":{"points":len(values),"min":min(extremes),"max":max(extremes),
                       "maxAbsoluteChange":max(abs(change) for change in extremes)},
            "sections":values}


OPERATORS = {"IS3-FORECAST":forecast,"IS3-SURFACE":interpolate,"IS3-INUNDATION":inundation,"IS3-PROFILE":profile}
