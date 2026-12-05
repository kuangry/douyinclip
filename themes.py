"""Tenfold-inspired visual themes and offline Pillow artwork for DouyinClip."""
from __future__ import annotations

from dataclasses import dataclass
from functools import lru_cache
import math
from PIL import Image, ImageDraw, ImageFilter


@dataclass(frozen=True)
class ThemeSpec:
    id: str
    name: str
    english: str
    tagline: str
    description: str
    dark: bool
    bg: str
    sidebar: str
    surface: str
    field: str
    hover: str
    text: str
    secondary: str
    muted: str
    accent: str
    accent_hover: str
    accent_text: str
    line: str
    select: str
    error: str
    success: str
    font: str
    title_font: str
    mono_font: str
    radius: int
    button_radius: int
    cover_radius: int
    border_width: int
    shadow: int
    kind: str
    swatches: tuple[str, ...]


_DEFAULT_FONT = "Microsoft YaHei UI"
_MONO = "Consolas"
CATALOG: tuple[ThemeSpec, ...] = (
    ThemeSpec("ink", "山间一盏", "SHAN JIAN", "一盏茶的留白", "水墨山峰、宣纸肌理与朱印色，安静而温润。", False,
        "#F5F3EB", "#EEECE3", "#FBFAF5", "#EFEEE7", "#E8E7DD", "#333C32", "#596252", "#626A56", "#4B5A40", "#394632", "#FFFFFF", "#D8D8CC", "#E1E4D9", "#A14D38", "#4F7250", _DEFAULT_FONT, "SimSun", _MONO, 4, 4, 4, 1, 1, "ink", ("#F5F3EB", "#333C32", "#4B5A40", "#A14D38")),
    ThemeSpec("glass", "今天很轻", "DAYLIGHT", "把远方装进玻璃", "山景蓝天与通透玻璃层次，轻盈明亮。", False,
        "#8DAAB5", "#7897A3", "#AFC4C9", "#78939E", "#A6C2C8", "#112F3B", "#132F3D", "#132F3D", "#D8F0F1", "#C5E2E6", "#274752", "#B8D0D5", "#D5E9EC", "#B75B55", "#BBD8C4", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 18, 18, 18, 1, 2, "glass", ("#8DAAB5", "#D8F0F1", "#F8FCFC", "#7396A9")),
    ThemeSpec("notes", "小纸条", "PAPER DAY", "把灵感贴在这里", "低饱和便签拼贴，带一点纸张阴影和手账感。", False,
        "#F8F7F2", "#F0EEE5", "#FCFBF7", "#F2F0E9", "#E8E6D9", "#38382F", "#646452", "#696954", "#626E43", "#53603A", "#FFFFFF", "#DEDDCF", "#E8E8D8", "#A85E53", "#71815A", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 10, 8, 4, 1, 2, "notes", ("#F8F7F2", "#D9DFBC", "#E8D3C8", "#D9D8EA")),
    ThemeSpec("swiss", "格序", "GRID", "让秩序容纳创意", "瑞士网格、理性留白与蓝红几何强调。", False,
        "#F3F1E8", "#EBE9E0", "#FAF9F4", "#F0EEE5", "#E8E6DC", "#20211E", "#50514B", "#696A62", "#2346E8", "#1938C5", "#FFFFFF", "#C9C8BF", "#E0E5FA", "#F24B2C", "#4F7450", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 0, 0, 0, 1, 0, "swiss", ("#F3F1E8", "#20211E", "#2346E8", "#F24B2C")),
    ThemeSpec("brutal", "不按常理", "OFFSCRIPT", "大胆一点，越界一点", "酸黄撞色、粗黑边框与直接醒目的硬阴影。", False,
        "#FFF9ED", "#F5EEDC", "#FFFEF9", "#F5F0E5", "#F4E5B8", "#171717", "#46433C", "#686258", "#E7FC70", "#D4EB53", "#171717", "#171717", "#E7FC70", "#B83C32", "#477346", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 2, 2, 2, 2, 4, "brutal", ("#FFF9ED", "#171717", "#E7FC70", "#D5C7F5")),
    ThemeSpec("aurora", "入夜", "AFTERHOURS", "让声音陪你慢下来", "深色夜幕、柔紫极光与一点静谧的青绿光。", True,
        "#0D1015", "#11151B", "#171B22", "#12161D", "#20232D", "#ECEEF1", "#B4B8C2", "#9298A7", "#BAACF4", "#C9BDF8", "#181521", "#30343D", "#292438", "#F17C78", "#83BC9A", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 14, 10, 14, 1, 2, "aurora", ("#0D1015", "#BAACF4", "#647C76", "#ECEEF1")),
    ThemeSpec("botanical", "植觉", "HER", "让绿色温柔日常", "植物绿、奶油纸色与有机的叶片拱形。", False,
        "#F5F2E8", "#ECEBDD", "#FBF9F1", "#F0EEE3", "#E4E7D8", "#294635", "#526653", "#5E6B55", "#294635", "#20392B", "#F5F2E8", "#D6D9CA", "#E1E7D7", "#A74E43", "#53734A", _DEFAULT_FONT, "SimSun", _MONO, 18, 2, 18, 1, 1, "botanical", ("#F5F2E8", "#294635", "#859077", "#D6D9CA")),
    ThemeSpec("pixel", "支线", "SIDEQUEST", "日常也能玩成冒险", "复古像素岛、点阵与游戏面板的轻快紫调。", False,
        "#F6F3EC", "#EAE6F1", "#FBF9F2", "#F0EDF4", "#E8E0F0", "#40344F", "#655675", "#6F6180", "#765E9E", "#624A88", "#FFFFFF", "#D9D2DD", "#E7E0F2", "#A84E55", "#688650", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 0, 0, 0, 2, 3, "pixel", ("#F6F3EC", "#40344F", "#8B75B1", "#D1C3E0")),
    ThemeSpec("architecture", "之间", "STILL", "在光线与空白之间", "建筑极简、暖灰纸色与克制的构线网格。", False,
        "#F1EFEA", "#E9E7E0", "#FAF9F6", "#F0EEE9", "#E7E5DF", "#282923", "#55564F", "#62645A", "#626A56", "#515844", "#FFFFFF", "#D7D5CE", "#E4E3DB", "#A84E43", "#607353", _DEFAULT_FONT, "SimSun", _MONO, 0, 0, 0, 1, 0, "architecture", ("#F1EFEA", "#282923", "#939588", "#777E6B")),
    ThemeSpec("chrome", "轨道", "ORBIT", "未来触手可及", "银色金属带、工业标记与轨道圆环。", False,
        "#E7E8EA", "#DDE0E3", "#F5F6F7", "#E3E5E7", "#D5D9DD", "#202329", "#4C535A", "#596169", "#4F6375", "#3B4D5D", "#FFFFFF", "#C7CBD0", "#DCE3E9", "#A8433F", "#52724F", _DEFAULT_FONT, "Microsoft YaHei UI", _MONO, 16, 16, 16, 1, 2, "chrome", ("#F7F9FA", "#B8C0C8", "#59626B", "#202329")),
)
DEFAULT_THEME = "aurora"
_THEME_BY_ID = {theme.id: theme for theme in CATALOG}


def get_theme(theme_id: str | None = None) -> ThemeSpec:
    """Return a catalog theme, falling back to the default for unknown IDs."""
    return _THEME_BY_ID.get(theme_id or DEFAULT_THEME, _THEME_BY_ID[DEFAULT_THEME])


def _rgb(color: str) -> tuple[int, int, int]:
    color = color.lstrip("#")[:6]
    return tuple(int(color[i:i + 2], 16) for i in (0, 2, 4))  # type: ignore[return-value]


def _mix(a: tuple[int, int, int], b: tuple[int, int, int], t: float) -> tuple[int, int, int]:
    return tuple(round(x * (1 - t) + y * t) for x, y in zip(a, b))  # type: ignore[return-value]


def _gradient(size: tuple[int, int], top: str, bottom: str) -> Image.Image:
    w, h = size
    im = Image.new("RGB", size, top)
    p = im.load(); a, b = _rgb(top), _rgb(bottom)
    for y in range(h):
        c = _mix(a, b, y / max(1, h - 1))
        for x in range(w): p[x, y] = c
    return im


def _line(draw: ImageDraw.ImageDraw, xy, fill, width=1):
    draw.line(xy, fill=fill, width=max(1, width))


def _paint_motif(theme: ThemeSpec, width: int, height: int) -> Image.Image:
    w, h = max(1, width), max(1, height)
    c = theme.swatches
    im = _gradient((w, h), theme.bg, theme.surface if theme.dark else theme.bg)
    d = ImageDraw.Draw(im, "RGBA")
    scale = min(w, h)
    kind = theme.kind
    if kind == "ink":
        # Soft layered mountain ridges and a restrained vermilion seal.
        d.polygon([(0,h*.68),(w*.18,h*.34),(w*.29,h*.55),(w*.48,h*.2),(w*.7,h*.62),(w*.82,h*.42),(w,h*.68),(w,h),(0,h)], fill=(*_rgb("#AAB19D"),105))
        d.polygon([(0,h*.78),(w*.22,h*.53),(w*.38,h*.72),(w*.61,h*.43),(w*.79,h*.72),(w,h*.56),(w,h),(0,h)], fill=(*_rgb("#727E68"),150))
        for i in range(25):
            x=(i*37)%w; y=(i*19)%h
            d.point((x,y), fill=(*_rgb("#857F6B"),35))
        s=max(8,int(scale*.16)); sx0=max(1,w-s-5); sx1=max(sx0+2,w-5); sy1=max(7,s+5)
        d.rectangle((sx0,5,sx1,sy1), outline=c[3], width=max(1,s//12))
        d.rectangle((sx0+2,8,max(sx0+3,sx1-2),max(9,sy1-2)), fill=c[3])
    elif kind == "glass":
        im = _gradient((w,h), "#9FC5D1", "#526F7A"); d=ImageDraw.Draw(im,"RGBA")
        d.ellipse((w*.58,-h*.65,w*1.08,h*.2), fill=(245,251,241,110))
        d.polygon([(0,h*.68),(w*.2,h*.32),(w*.39,h*.64),(w*.62,h*.25),(w*.82,h*.63),(w,h*.38),(w,h),(0,h)], fill=(67,103,113,135))
        d.polygon([(0,h*.8),(w*.22,h*.58),(w*.47,h*.76),(w*.72,h*.51),(w,h*.77),(w,h),(0,h)], fill=(33,70,76,160))
        d.rounded_rectangle((w*.62,h*.12,w*.92,h*.72), radius=max(3,int(scale*.08)), fill=(245,250,250,48), outline=(255,255,255,105), width=max(1,scale//60))
        _line(d,[(w*.68,h*.2),(w*.85,h*.2)],(255,255,255,110),max(1,scale//55))
    elif kind == "notes":
        d.rectangle((w*.07,h*.15,w*.49,h*.74), fill=(215,223,188,210)); d.rectangle((w*.11,h*.2,w*.45,h*.68), outline=(255,255,255,120), width=1)
        d.rectangle((w*.54,h*.08,w*.91,h*.62), fill=(232,211,200,220)); d.rectangle((w*.58,h*.14,w*.87,h*.56), fill=(240,222,212,190))
        d.rectangle((w*.28,h*.49,w*.72,h*.93), fill=(218,216,235,225))
        for i in range(4): _line(d,[(w*.34,h*(.61+i*.065)),(w*.65,h*(.61+i*.065))],(94,91,81,75),max(1,scale//90))
        d.polygon([(w*.76,h*.78),(w*.87,h*.67),(w*.92,h*.83),(w*.81,h*.9)], fill=(202,184,147,180))
    elif kind == "swiss":
        step=max(8,int(scale*.16))
        for x in range(0,w,step): _line(d,[(x,0),(x,h)],(32,33,30,25),1)
        for y in range(0,h,step): _line(d,[(0,y),(w,y)],(32,33,30,25),1)
        d.rectangle((w*.08,h*.16,w*.44,h*.53), fill=c[2]); d.ellipse((w*.58,h*.17,w*.84,h*.43), fill=c[3]); d.rectangle((w*.55,h*.57,w*.91,h*.83), fill=(*_rgb(c[0]),240))
        _line(d,[(w*.08,h*.74),(w*.48,h*.74)],c[1],max(1,scale//50))
    elif kind == "brutal":
        d.rectangle((w*.08,h*.16,w*.58,h*.76), fill=c[2], outline=c[1], width=max(2,scale//45))
        d.rectangle((w*.16,h*.26,w*.66,h*.85), outline=c[1], width=max(2,scale//45))
        d.polygon([(w*.78,h*.16),(w*.94,h*.31),(w*.78,h*.46),(w*.62,h*.31)], fill=c[3], outline=c[1])
        for i in range(5): _line(d,[(w*.08,h*(.88+i*.018)),(w*.48,h*(.88+i*.018))],c[1],1)
    elif kind == "aurora":
        glow=Image.new("RGBA",(w,h),(0,0,0,0)); gd=ImageDraw.Draw(glow)
        gd.ellipse((-w*.15,h*.05,w*.55,h*1.25),fill=(142,105,227,115)); gd.ellipse((w*.38,-h*.5,w*1.15,h*.88),fill=(68,179,151,105)); glow=glow.filter(ImageFilter.GaussianBlur(max(2,int(scale*.16))))
        im=Image.alpha_composite(im.convert("RGBA"),glow).convert("RGB"); d=ImageDraw.Draw(im,"RGBA")
        d.arc((w*.12,h*.12,w*.92,h*1.12),190,335,fill=(192,176,244,130),width=max(1,scale//55)); d.arc((w*.2,h*.2,w*.83,h*.92),190,335,fill=(108,193,166,105),width=max(1,scale//80))
    elif kind == "botanical":
        for bx in (w*.25,w*.72):
            d.arc((bx-scale*.28,h*.2,bx+scale*.28,h*1.3),180,360,fill=(*_rgb(c[1]),170),width=max(2,scale//35))
            _line(d,[(bx,h*.91),(bx,h*.35)],(*_rgb(c[1]),150),max(1,scale//60))
            for k in range(5):
                yy=h*(.42+k*.085); side=-1 if k%2==0 else 1
                d.ellipse((bx-scale*.2 if side<0 else bx,yy-scale*.04,bx if side<0 else bx+scale*.2,yy+scale*.035), fill=(*_rgb("#91A17E"),155))
                _line(d,[(bx,yy),(bx+side*scale*.18,yy-scale*.015)],(*_rgb(c[1]),110),1)
        d.ellipse((w*.41,h*.68,w*.59,h*.96), fill=(*_rgb("#D7D6C5"),140))
    elif kind == "pixel":
        # Stepped pixel islands with dotted sky.
        step=max(3,int(scale*.065))
        for y in range(step//2,h,step*2):
            for x in range(step//2,w,step*2): d.rectangle((x,y,x+max(1,step//5),y+max(1,step//5)), fill=(*_rgb(c[1]),70))
        d.rectangle((w*.12,h*.58,w*.28,h*.78),fill=c[2]); d.rectangle((w*.2,h*.43,w*.36,h*.78),fill=c[2]); d.rectangle((w*.28,h*.54,w*.44,h*.78),fill=c[2])
        d.rectangle((w*.56,h*.66,w*.7,h*.84),fill=c[3]); d.rectangle((w*.62,h*.51,w*.76,h*.84),fill=c[3]); d.rectangle((w*.7,h*.62,w*.86,h*.84),fill=c[3])
        d.rectangle((w*.1,h*.78,w*.9,h*.86),fill=c[1])
    elif kind == "architecture":
        step=max(8,int(scale*.16))
        for x in range(0,w,step): _line(d,[(x,0),(x,h)],(40,41,35,22),1)
        for y in range(0,h,step): _line(d,[(0,y),(w,y)],(40,41,35,22),1)
        d.rectangle((w*.18,h*.2,w*.48,h*.82), outline=(104,108,99,160), width=max(1,scale//70))
        d.rectangle((w*.28,h*.35,w*.39,h*.82), fill=(221,218,208,185))
        d.rectangle((w*.56,h*.12,w*.83,h*.7), outline=(122,126,115,135), width=max(1,scale//90))
        _line(d,[(w*.08,h*.84),(w*.92,h*.84)],(76,79,72,150),max(1,scale//70))
        for x in (w*.18,w*.48,w*.56,w*.83): _line(d,[(x,h*.13),(x,h*.88)],(75,78,70,50),1)
    elif kind == "chrome":
        for i in range(8):
            yy=h*(.14+i*.1); t=i/7; col=_mix(_rgb("#F8FAFB"),_rgb("#626D77"), t if i%2 else t*.52)
            d.rectangle((0,yy,w,yy+h*.075), fill=(*col,225))
            _line(d,[(0,yy),(w,yy)],(255,255,255,190),1)
        cx,cy=w*.72,h*.52; r=scale*.22
        d.ellipse((cx-r,cy-r*.62,cx+r,cy+r*.62), outline=(77,87,97,220), width=max(1,scale//35))
        d.ellipse((cx-r*.83,cy-r,cx+r*.83,cy+r), outline=(255,255,255,220), width=max(1,scale//50))
        d.ellipse((cx-2,cy-2,cx+2,cy+2), fill=(70,80,90,230))
    return im


@lru_cache(maxsize=32)
def _cached_motif(theme_id: str, width: int, height: int) -> Image.Image:
    return _paint_motif(get_theme(theme_id), width, height)


def render_motif(theme: ThemeSpec, width: int, height: int) -> Image.Image:
    """Render a compact RGB decorative strip, cached for at most 32 sizes/themes."""
    return _cached_motif(theme.id, max(1, int(width)), max(1, int(height))).copy()


def render_preview(theme: ThemeSpec, width: int = 160, height: int = 96) -> Image.Image:
    """Draw a small offline miniapp preview with sidebar, search and three covers."""
    w, h = max(24, int(width)), max(24, int(height))
    im = Image.new("RGB", (w, h), theme.bg); d = ImageDraw.Draw(im)
    s = max(1, w / 160); top_h=max(10,int(h*.14)); side_w=max(12,int(w*.19))
    d.rectangle((0,0,w,top_h), fill=theme.surface)
    d.rectangle((0,top_h,side_w,h), fill=theme.sidebar)
    # Brand mark and window controls
    d.ellipse((int(6*s),int(top_h*.35),int(10*s),int(top_h*.72)),fill=theme.accent)
    for i,col in enumerate(("#E58D7C","#E1BD69","#77A98B")):
        x=w-int((19-i*5)*s); d.ellipse((x,top_h*.4,x+max(2,int(2*s)),top_h*.4+max(2,int(2*s))), fill=col)
    # Sidebar nav strokes
    for i in range(5):
        yy=top_h+int((9+i*10)*s)
        d.rounded_rectangle((int(5*s),yy,int((side_w/s-5)*s),yy+max(2,int(2*s))),radius=max(1,int(s)),fill=theme.accent if i==0 else theme.muted)
    area_x=side_w+int(8*s); area_w=w-area_x-int(7*s)
    # Search field
    search_y=top_h+int(5*s); search_h=max(6,int(9*s))
    d.rounded_rectangle((area_x,search_y,w-int(7*s),search_y+search_h),radius=max(1,int(theme.button_radius*s*.35)),fill=theme.field,outline=theme.line,width=1)
    d.ellipse((area_x+int(4*s),search_y+int(2*s),area_x+int(7*s),search_y+int(5*s)),outline=theme.muted,width=1)
    d.line((area_x+int(7*s),search_y+int(5*s),area_x+int(9*s),search_y+int(7*s)),fill=theme.muted,width=1)
    # Video cover cards; the motif serves as abstract artwork, never real media.
    gap=max(2,int(4*s)); card_y=search_y+search_h+int(6*s); card_h=max(10,h-card_y-int(14*s)); card_w=max(4,(area_w-gap*2)//3)
    motif=render_motif(theme,max(1,card_w),max(1,card_h))
    for i in range(3):
        x=area_x+i*(card_w+gap)
        d.rounded_rectangle((x,card_y,x+card_w,card_y+card_h),radius=max(1,int(theme.cover_radius*s*.4)),fill=theme.surface,outline=theme.line,width=1)
        art=motif.crop((0,0,card_w,card_h))
        mask=Image.new("L",(card_w,card_h),0); md=ImageDraw.Draw(mask); md.rounded_rectangle((0,0,card_w,card_h),radius=max(1,int(theme.cover_radius*s*.4)),fill=255)
        im.paste(art,(x,card_y),mask)
        d=ImageDraw.Draw(im); d.rounded_rectangle((x+int(3*s),card_y+card_h-int(5*s),x+card_w-int(3*s),card_y+card_h-int(3*s)),radius=1,fill=theme.accent)
    return im.convert("RGB")


__all__ = ["ThemeSpec", "CATALOG", "DEFAULT_THEME", "get_theme", "render_motif", "render_preview"]
