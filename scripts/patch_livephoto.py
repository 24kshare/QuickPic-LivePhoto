"""Patch the QuickPic viewers to expose a "动态照片" menu item.

Usage: patch_livephoto.py DECODED_ROOT

QuickPic 11.x has two viewer controllers that both inflate res/menu/picture:

  com.alensw.ui.c.as   modern viewer  (GalleryActivity -> z grid -> as)
  com.alensw.ui.c.dp   legacy viewer  (bf grid -> dp)

Menu build hook is placed immediately before the existing
`ViewerControls.configure(...)` call, i.e. after the XML has been inflated and
the controller has removed items that do not apply. That avoids the icon pass
inside com.alensw.b.g.b touching our runtime-only item.

Path source:
  as -> field l:Lcom/alensw/bean/CommonFile; -> a()Ljava/lang/String;  (path)
  dp -> protected n()Ljava/lang/String;
"""
from pathlib import Path
import json
import re
import sys

HELPER = "Lio/quickpic/livephoto/LivePhotoUi;"
ACTIVITY = "io.quickpic.livephoto.LivePhotoActivity"
LAUNCH_ANCHOR = ("    invoke-direct/range {p0 .. p1}, "
                 "Lio/github/jason840709/quickpic/GalleryActivity;->"
                 "onCreate__$appendSource5(Landroid/os/Bundle;)V\n")

# 只在 logcat 里留一条启动标记，不再弹 Toast（用户要求去掉启动提示）。
# 保留 "LP test build v28" 字符串供 patch_launch 的幂等检测使用。
LAUNCH_HOOK = (
    "    const-string v0, \"LivePhoto\"\n"
    "    const-string v1, \"app launched: LP test build v27\"\n"
    "    invoke-static {v0, v1}, Landroid/util/Log;->i(Ljava/lang/String;"
    "Ljava/lang/String;)I\n"
)

VIEWER_CONTROLS = ("    invoke-static {v0, p1}, "
                   "Lcom/alensw/jni/ViewerControls;->configure"
                   "(Landroid/content/Context;Landroid/view/Menu;)V\n")

# ---------------------------------------------------------------- as (modern)

AS_CONFIGURE_HOOK = (
    "    iget-object v6, p0, Lcom/alensw/ui/c/as;->l:Lcom/alensw/bean/CommonFile;\n"
    f"    invoke-static {{v0, p1, v6}}, {HELPER}->configure(Landroid/content/Context;"
    "Landroid/view/Menu;Ljava/lang/Object;)V\n"
)

AS_MENU_HOOK = (
    "    invoke-interface {p1}, Landroid/view/MenuItem;->getItemId()I\n"
    "    move-result v6\n"
    f"    invoke-static {{}}, {HELPER}->menuId()I\n"
    "    move-result v7\n"
    "    if-ne v6, v7, :livephoto_as_menu_continue\n"
    "    iget-object v6, p0, Lcom/alensw/ui/c/as;->C:Lcom/alensw/ui/c/cx;\n"
    "    iget-object v7, p0, Lcom/alensw/ui/c/as;->l:Lcom/alensw/bean/CommonFile;\n"
    f"    invoke-static {{v6, v7}}, {HELPER}->onMenu(Landroid/content/Context;"
    "Ljava/lang/Object;)V\n"
    "    const/4 v6, 0x1\n"
    "    return v6\n"
    "    :livephoto_as_menu_continue\n"
)

# ---------------------------------------------------------------- dp (legacy)

# dp 才是 GalleryActivity -> z 网格 -> 看图 实际使用的查看器。
# 它的 n() 返回 MIME（PictureView.getMimeType / adapter.g(index)），不是路径，
# 所以必须从 adapter 取：com.alensw.a.e extends java.io.File，c(index) 就是当前项的 File。
DP_CONFIGURE_HOOK = (
    # 注意：本方法结尾是 return v2（v2 = 0x1），所以绝不能用 v2 当临时变量。
    "    iget-object v6, p0, Lcom/alensw/ui/c/dp;->m:Lcom/alensw/a/e;\n"
    "    const/4 v4, 0x0\n"
    "    if-eqz v6, :livephoto_dp_cfg_nofile\n"
    "    iget v3, v6, Lcom/alensw/a/e;->c:I\n"
    "    invoke-virtual {v6, v3}, Lcom/alensw/a/e;->c(I)Ljava/io/File;\n"
    "    move-result-object v4\n"
    "    :livephoto_dp_cfg_nofile\n"
    "    if-nez v4, :livephoto_dp_cfg_hasobj\n"
    "    iget-object v4, p0, Lcom/alensw/ui/c/dp;->o:Landroid/net/Uri;\n"
    "    :livephoto_dp_cfg_hasobj\n"
    f"    invoke-static {{v0, p1, v4}}, {HELPER}->configure(Landroid/content/Context;"
    "Landroid/view/Menu;Ljava/lang/Object;)V\n"
)

DP_MENU_HOOK = (
    "    invoke-interface {p1}, Landroid/view/MenuItem;->getItemId()I\n"
    "    move-result v6\n"
    f"    invoke-static {{}}, {HELPER}->menuId()I\n"
    "    move-result v0\n"
    "    if-ne v6, v0, :livephoto_dp_continue\n"
    "    iget-object v0, p0, Lcom/alensw/ui/c/dp;->C:Lcom/alensw/ui/c/cx;\n"
    "    const/4 v1, 0x0\n"
    "    iget-object v6, p0, Lcom/alensw/ui/c/dp;->m:Lcom/alensw/a/e;\n"
    "    if-eqz v6, :livephoto_dp_menu_nofile\n"
    "    iget v2, v6, Lcom/alensw/a/e;->c:I\n"
    "    invoke-virtual {v6, v2}, Lcom/alensw/a/e;->c(I)Ljava/io/File;\n"
    "    move-result-object v1\n"
    "    :livephoto_dp_menu_nofile\n"
    "    if-nez v1, :livephoto_dp_menu_hasobj\n"
    "    iget-object v1, p0, Lcom/alensw/ui/c/dp;->o:Landroid/net/Uri;\n"
    "    :livephoto_dp_menu_hasobj\n"
    f"    invoke-static {{v0, v1}}, {HELPER}->onMenu(Landroid/content/Context;"
    "Ljava/lang/Object;)V\n"
    "    const/4 v0, 0x1\n"
    "    return v0\n"
    "    :livephoto_dp_continue\n"
)


def grow_locals(text, signature, needed):
    """Raise .locals to `needed` if the method declares fewer registers."""
    start = text.index(signature)
    match = re.compile(r"(?m)^    \.locals (\d+)$").search(text, start)
    if not match:
        raise ValueError("No .locals in " + signature)
    if int(match.group(1)) >= needed:
        return text
    replacement = "    .locals %d" % needed
    return text[:match.start()] + replacement + text[match.end():]


def inject_before(text, signature, anchor, hook, marker, needed_locals=0):
    if marker in text:
        return text, False
    if needed_locals:
        text = grow_locals(text, signature, needed_locals)
    position = text.index(anchor)
    return text[:position] + hook + text[position:], True


def inject_at_start(text, signature, hook, marker, needed_locals=0):
    if marker in text:
        return text, False
    if needed_locals:
        text = grow_locals(text, signature, needed_locals)
    start = text.index(signature)
    match = re.compile(r"(?m)^    \.locals \d+$").search(text, start)
    if not match:
        raise ValueError("No .locals in " + signature)
    position = match.end() + 1
    return text[:position] + hook + text[position:], True


def patch_launch(root):
    """启动时在 logcat 留一条标记（不弹 Toast）。"""
    activity = root / "smali/io/github/jason840709/quickpic/GalleryActivity.smali"
    if not activity.is_file():
        return False
    text = activity.read_text()
    if "LP test build v28" in text:
        return False
    text = grow_locals(text, ".method public onCreate(Landroid/os/Bundle;)V", 3)
    position = text.index(LAUNCH_ANCHOR)
    text = text[:position] + LAUNCH_HOOK + text[position:]
    activity.write_text(text)
    return True


def patch_manifest(root):
    path = Path(root) / "AndroidManifest.xml"
    text = path.read_text()
    if ACTIVITY in text:
        return False
    entry = (
        '        <activity android:configChanges="keyboardHidden|orientation|screenSize" '
        'android:exported="false" '
        f'android:name="{ACTIVITY}" '
        'android:theme="@android:style/Theme.NoTitleBar.Fullscreen" />\n'
    )
    index = text.rindex("</application>")
    text = text[:index] + entry + text[index:]
    path.write_text(text)
    return True


def patch_controller(root, relative, configure, menu, locals_needed):
    controller = root / relative
    if not controller.is_file():
        raise ValueError("Missing viewer controller: " + relative)
    text = controller.read_text()
    text, configure_done = inject_before(
        text, ".method public a(Landroid/view/Menu;)Z",
        VIEWER_CONTROLS, configure, "LivePhotoUi;->configure", locals_needed)
    text, menu_done = inject_at_start(
        text, ".method public a(Landroid/view/MenuItem;)Z",
        menu, "LivePhotoUi;->onMenu", locals_needed)
    controller.write_text(text)
    return {"configure": configure_done, "menu": menu_done}


# ------------------------------------------------------------ 网格角标

GRID = "smali/com/alensw/ui/view/ImageGridView.smali"
GRID_CELL_DRAW = ".method protected a(Landroid/graphics/Canvas;ILandroid/graphics/RectF;)V"
# 关键（v27 修复）：hook 必须插在 :cond_5 标签【之后】、return-void 之前。
# v18~v27 错误地插在 :cond_5 之前，而绘制方法末尾有两处跳转：
#   if-eqz v0, :cond_5   (RippleDrawable 为 null)
#   if-ne p2, v0, :cond_5 (当前格子不是被按下的格子 aw)
# 普通格子会跳到 :cond_5，从而跳过插在标签之前的 hook；
# 只有被点击（p2 == aw）的格子才顺序流经 hook —— 这正是
# “只有点过的那张才显示角标”的根因。把 hook 移到标签之后即可覆盖所有格子。
GRID_ANCHOR = "    :cond_5\n    return-void\n"

# p0=this p1=canvas p2=index p3=rect，正好落在连续的 v10..v13 上，不必动 .locals
GRID_HOOK = (
    "    invoke-static {p0, p1, p2, p3}, Lio/quickpic/livephoto/LivePhotoUi;->"
    "drawBadge(Ljava/lang/Object;Landroid/graphics/Canvas;ILandroid/graphics/RectF;)V\n"
)

# 网格 adapter 的 lpFile(int)：返回该格子对应的真实文件对象。
# 关键教训（v27）：GalleryActivity 实际用的是 bf 图片网格（adapter=bq），
# 不是 bz 文件夹网格（adapter=ci）。只注入 ci 时 drawBadge 永远不会被调用，
# 因为 bq 没有 lpFile —— 这就是 v18 日志里一条 badge 都没有的原因。
LP_FILE_BQ = """
.method public lpFile(I)Ljava/io/File;
    .locals 2

    const/4 v0, 0x0

    iget-object v1, p0, Lcom/alensw/ui/c/bq;->a:Lcom/alensw/ui/c/bf;

    if-eqz v1, :lp_file_ret

    iget-object v1, v1, Lcom/alensw/ui/c/bf;->g:Lcom/alensw/a/e;

    if-eqz v1, :lp_file_ret

    invoke-virtual {v1, p1}, Lcom/alensw/a/e;->c(I)Ljava/io/File;

    move-result-object v0

    :lp_file_ret
    return-object v0
.end method
"""

# z 时间线/相册网格（adapter=ae）：CommonFolder.a(index) 得到 CommonFile。
LP_FILE_AE = """
.method public lpFile(I)Ljava/lang/Object;
    .locals 2

    const/4 v0, 0x0

    iget-object v1, p0, Lcom/alensw/ui/c/ae;->a:Lcom/alensw/ui/c/z;

    if-eqz v1, :lp_file_ret

    iget-object v1, v1, Lcom/alensw/ui/c/z;->y:Lcom/alensw/bean/CommonFolder;

    if-eqz v1, :lp_file_ret

    invoke-virtual {v1, p1}, Lcom/alensw/bean/CommonFolder;->a(I)Lcom/alensw/bean/CommonFile;

    move-result-object v0

    :lp_file_ret
    return-object v0
.end method
"""

# bz 文件夹网格（adapter=ci）保留，但注意 e 本身是目录，isFile() 常为 false。
LP_FILE_CI = """
.method public lpFile(I)Ljava/io/File;
    .locals 2

    const/4 v0, 0x0

    iget-object v1, p0, Lcom/alensw/ui/c/ci;->a:Lcom/alensw/ui/c/bz;

    if-eqz v1, :lp_file_ret

    iget-object v1, v1, Lcom/alensw/ui/c/bz;->l:Lcom/alensw/a/x;

    if-eqz v1, :lp_file_ret

    invoke-virtual {v1, p1}, Lcom/alensw/a/x;->b(I)Lcom/alensw/a/e;

    move-result-object v0

    :lp_file_ret
    return-object v0
.end method
"""

# adapter 相对路径 -> 要注入的 lpFile 方法体
GRID_ADAPTERS = {
    "smali/com/alensw/ui/c/bq.smali": LP_FILE_BQ,
    "smali/com/alensw/ui/c/ae.smali": LP_FILE_AE,
    "smali/com/alensw/ui/c/ci.smali": LP_FILE_CI,
}


def patch_grid(root):
    """网格缩略图上的 LIVE 角标。

    ImageGridView.a(Canvas,int,RectF) 画单个格子，画完后在唯一出口
    (:cond_5 -> return-void) 之前回调 helper。helper 用反射从 r 字段取
    当前 adapter，调它的 lpFile(index) 得到该格子的文件。
    三种网格都注入：bf 图片网格(bq) / z 网格(ae) / bz 文件夹网格(ci)。
    """
    result = {}
    grid = Path(root) / GRID
    if not grid.is_file():
        return {"cell": False, "adapters": result}

    text = grid.read_text()
    cell = False
    if "LivePhotoUi;->drawBadge" not in text:
        start = text.index(GRID_CELL_DRAW)
        position = text.index(GRID_ANCHOR, start)
        # 插在 ":cond_5\n" 之后、"return-void" 之前：所有格子（含被
        # if-eqz/if-ne 跳转到 cond_5 的普通格子）绘制完都会流经这里。
        anchor_len = len("    :cond_5\n")
        insert_at = position + anchor_len
        text = text[:insert_at] + GRID_HOOK + text[insert_at:]
        grid.write_text(text)
        cell = True
    result["cell"] = cell

    for relative, method in GRID_ADAPTERS.items():
        path = Path(root) / relative
        if not path.is_file():
            result[relative] = "missing"
            continue
        source = path.read_text()
        if "lpFile" not in source:
            path.write_text(source.rstrip() + "\n" + method)
            result[relative] = "injected"
        else:
            result[relative] = "already"
    return result


# ------------------------------------------------------------ 设置项

VIEW_TITLE = "@string/view"
AUTOPLAY_KEY = "livephoto_autoplay"
AUTOPLAY_SWITCH = (
    '<SwitchPreference android:icon="@drawable/ic_slideshow" android:key="' + AUTOPLAY_KEY + '" '
    'android:title="自动播放动态照片" '
    'android:summary="打开动态照片时自动进入播放页，默认关（点 LIVE 播放）" '
    'android:defaultValue="false" />'
)

def insert_into_screen(text, title, block):
    """把 block 插到 android:title="title" 那个 PreferenceScreen 的末尾。"""
    marker = 'android:title="%s"' % title
    index = text.find(marker)
    if index < 0:
        return text, False
    start = text.rfind("<PreferenceScreen", 0, index)
    if start < 0:
        return text, False

    position = start
    depth = 0
    while True:
        opening = text.find("<PreferenceScreen", position)
        closing = text.find("</PreferenceScreen>", position)
        if closing < 0:
            return text, False
        if 0 <= opening < closing:
            depth += 1
            position = opening + 1
        else:
            depth -= 1
            if depth == 0:
                line_start = text.rfind("\n", 0, closing) + 1
                indent = text[line_start:closing]
                if indent.strip():
                    line_start = closing
                    indent = " " * 8
                padding = indent + "    "
                body = block.replace("\n", "\n" + padding)
                return text[:line_start] + padding + body + "\n" + text[line_start:], True
            position = closing + 1


def insert_before_category(text, screen_title, category_title, block):
    """把 block 插到某个 PreferenceCategory 之前（同一设置页里）。"""
    marker = 'android:title="%s"' % category_title
    index = text.find(marker)
    if index < 0:
        return None
    category = text.rfind("<PreferenceCategory", 0, index)
    if category < 0:
        return None
    screen = text.rfind("<PreferenceScreen", 0, category)
    if screen < 0 or ('android:title="%s"' % screen_title) not in text[screen:category]:
        return None
    line_start = text.rfind("\n", 0, category) + 1
    indent = text[line_start:category]
    if indent.strip():
        line_start = category
        indent = " " * 8
    padding = indent
    body = block.replace("\n", "\n" + padding)
    return text[:line_start] + padding + body + "\n" + text[line_start:]


def patch_prefs(root):
    """只保留关于页的协议来源链接；自动播放开关已按用户要求去掉。"""
    result = {}
    for path in sorted((Path(root) / "res").glob("xml*/main_pref.xml")):
        text = path.read_text()
        result[path.name] = "livephoto_source" in text
    return result

BACK_OWNER = "smali/com/alensw/ui/c/cx.smali"
BACK_HOOK = (
    "    invoke-static {}, Lio/quickpic/livephoto/LivePhotoUi;->handleBack()Z\n"
    "    move-result v0\n"
    "    if-eqz v0, :livephoto_back_continue\n"
    "    return-void\n"
    "    :livephoto_back_continue\n"
)


def patch_back(root):
    """返回键先关播放浮层。"""
    path = Path(root) / BACK_OWNER
    if not path.is_file():
        return False
    text = path.read_text()
    if "LivePhotoUi;->handleBack" in text:
        return False
    text, done = inject_at_start(text, ".method public onBackPressed()V",
                                 BACK_HOOK, "LivePhotoUi;->handleBack", 0)
    if done:
        path.write_text(text)
    return done


# ------------------------------------------------------------ 缓存/数据库改到内部存储

CACHE_OWNER = "smali/com/alensw/b/c/b.smali"
CACHE_SIGNATURE = ".method public static b(Landroid/content/Context;)Ljava/io/File;"
CACHE_MARKER = "# lp-cache-internal"
# 原来：Environment.getExternalStorageDirectory() + /Android/data/<pkg> + /cache
#   → 落在外置存储，走 MediaProvider 的 FUSE 守护进程，高版本系统上偶发
#     SQLITE_CANTOPEN(code 14)，两个同源版本会同时中招。
# 改成：Context.getCacheDir()  →  /data/user/0/<pkg>/cache
#   → 内部私有目录，不经过 FUSE、不依赖 Android/data 权限，任何版本都无条件可写。
#   选 cacheDir 而不是 filesDir：allowBackup=true 且无 fullBackupContent 规则，
#   filesDir 会被 Auto Backup 尝试备份，cacheDir 默认不参与备份。
CACHE_BODY = """\
.method public static b(Landroid/content/Context;)Ljava/io/File;
    .locals 2

    # lp-cache-internal
    invoke-virtual {p0}, Landroid/content/Context;->getCacheDir()Ljava/io/File;

    move-result-object v0

    if-eqz v0, :cond_0

    invoke-virtual {v0}, Ljava/io/File;->exists()Z

    move-result v1

    if-nez v1, :cond_0

    invoke-virtual {v0}, Ljava/io/File;->mkdirs()Z

    :cond_0
    return-object v0
.end method
"""


def patch_cache_dir(root):
    """把缩略图数据库与临时目录从 Android/data 挪到应用内部 cache。"""
    path = Path(root) / CACHE_OWNER
    if not path.is_file():
        return False
    text = path.read_text()
    if CACHE_MARKER in text:
        return False
    start = text.index(CACHE_SIGNATURE)
    end = text.index(".end method", start) + len(".end method")
    text = text[:start] + CACHE_BODY.rstrip("\n") + text[end:]
    path.write_text(text)
    return True


# ------------------------------------------------------------ 详情对话框

DETAILS = "smali/com/alensw/ui/c/df.smali"
DETAILS_ANCHOR = "    :cond_b\n"
DETAILS_HOOK = (
    # v2 = ArrayList<Pair<Integer,String>>，v3/v4 在后续代码里会被重新赋值。
    "    iget-object v3, p0, Lcom/alensw/ui/c/df;->d:Landroid/content/Context;\n"
    "    iget-object v4, p0, Lcom/alensw/ui/c/df;->i:Ljava/lang/String;\n"
    "    invoke-static {v3, v2, v4}, Lio/quickpic/livephoto/LivePhotoDetails;->"
    "append(Landroid/content/Context;Ljava/util/ArrayList;Ljava/lang/String;)V\n"
)

DETAIL_STRINGS = (
    # name, default, 简体, 繁體, public id
    ("lp_detail_protocol", "Protocol", "协议", "協議", "0x7f0a0142"),
    ("lp_detail_duration", "Duration", "时长", "時長", "0x7f0a0143"),
    ("lp_detail_video_size", "Video size", "视频大小", "影片大小", "0x7f0a0144"),
    ("lp_detail_cover", "Cover frame", "封面时间点", "封面時間點", "0x7f0a0145"),
)


def patch_details(root):
    """详情对话框追加动态照片条目（协议/时长/视频大小/封面时间点）。"""
    result = {}
    path = Path(root) / DETAILS
    if not path.is_file():
        return {"dialog": False, "strings": []}
    text = path.read_text()
    if "LivePhotoDetails;->append" not in text:
        if DETAILS_ANCHOR not in text:
            raise ValueError("Missing details anchor in " + DETAILS)
        text = text.replace(DETAILS_ANCHOR, DETAILS_ANCHOR + DETAILS_HOOK, 1)
        path.write_text(text)
        result["dialog"] = True
    else:
        result["dialog"] = False

    changed = []
    for strings_path in sorted((Path(root) / "res").glob("values*/strings.xml")):
        folder = strings_path.parent.name
        traditional = folder.startswith("values-zh") and folder not in ("values-zh", "values-zh-rCN")
        text = strings_path.read_text()
        additions = []
        for name, default, simplified, trad, _ in DETAIL_STRINGS:
            if ('name="%s"' % name) in text:
                continue
            value = default if not folder.startswith("values-zh") else (trad if traditional else simplified)
            additions.append('    <string name="%s">%s</string>' % (name, value))
        if additions:
            index = text.rindex("</resources>")
            text = text[:index] + "\n".join(additions) + "\n" + text[index:]
            strings_path.write_text(text)
            changed.append(folder)

    public = Path(root) / "res/values/public.xml"
    text = public.read_text()
    additions = []
    for name, _, _, _, res_id in DETAIL_STRINGS:
        if ('name="%s"' % name) in text:
            continue
        additions.append('    <public type="string" name="%s" id="%s" />' % (name, res_id))
    if additions:
        index = text.rindex("</resources>")
        text = text[:index] + "\n".join(additions) + "\n" + text[index:]
        public.write_text(text)
        changed.append("public.xml")
    result["strings"] = changed
    return result


def patch(root):
    root = Path(root)
    return {
        "cache_dir": patch_cache_dir(root),
        "as": patch_controller(root, "smali/com/alensw/ui/c/as.smali",
                               AS_CONFIGURE_HOOK, AS_MENU_HOOK, 9),
        "dp": patch_controller(root, "smali/com/alensw/ui/c/dp.smali",
                               DP_CONFIGURE_HOOK, DP_MENU_HOOK, 0),
        "launch_banner": patch_launch(root),
        "activity_registered": patch_manifest(root),
        "grid_badge": patch_grid(root),
        "details": patch_details(root),
        "preferences": patch_prefs(root),
    }


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: patch_livephoto.py DECODED_ROOT")
    print(json.dumps(patch(sys.argv[1]), indent=2))
