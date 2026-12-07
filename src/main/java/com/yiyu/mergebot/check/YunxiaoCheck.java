package com.yiyu.mergebot.check;

import com.yiyu.mergebot.check.SelfCheckReport.Result;
import com.yiyu.mergebot.config.PollProperties;
import com.yiyu.mergebot.config.YunxiaoProperties;
import com.yiyu.mergebot.support.Texts;
import com.yiyu.mergebot.yunxiao.RepoItem;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import com.yiyu.mergebot.yunxiao.YunxiaoException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import static com.yiyu.mergebot.check.SelfCheckReport.Result.fail;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.pass;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.skip;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.warn;

/**
 * 第二组：云效令牌、读权限、仓库编号。
 *
 * 只读云效接口，不改任何东西。判定一律看异常带的 HTTP 状态码，
 * 不去 message 里找 "HTTP 401"——云效改一句文案这里就静默失效了。
 */
@Component
@ConditionalOnProperty(name = "mergebot.test-endpoints", havingValue = "true")
class YunxiaoCheck {

    /** 仓库编号最多验证这么多个，防止配了二十个仓库时自检跑成几分钟 */
    private static final int MAX_REPO_PROBE = 5;

    private final YunxiaoClient yunxiao;
    private final YunxiaoProperties yunxiaoProps;
    private final PollProperties pollProps;

    YunxiaoCheck(YunxiaoClient yunxiao, YunxiaoProperties yunxiaoProps, PollProperties pollProps) {
        this.yunxiao = yunxiao;
        this.yunxiaoProps = yunxiaoProps;
        this.pollProps = pollProps;
    }

    List<Result> check() {
        List<Result> items = new ArrayList<>();
        if (!filled(yunxiaoProps.getToken())) {
            items.add(skip("云效接口", "令牌都没填，这几项没法测。先补 yunxiao.token"));
            return items;
        }

        // 01 令牌 + 读代码库权限，一次调用同时验证两件事
        boolean canReadRepo = checkTokenAndRepoRead(items);

        LinkedHashSet<String> repoIds = configuredRepoIds();
        // 02 读合并请求权限。没有配置仓库时跳过，不硬凑一个结论
        checkOpenRequests(items, canReadRepo, repoIds);
        // 03 配置里的每个仓库编号是否真实存在
        items.add(repoIdsItem(canReadRepo, repoIds));
        // 04 写权限：确实没法自动验，明说
        items.add(writePermissionResult());
        return items;
    }

    /** @return 令牌能不能读代码库。后面的几项都靠它决定"继续测"还是"跳过" */
    private boolean checkTokenAndRepoRead(List<Result> items) {
        try {
            List<RepoItem> repos = yunxiao.listRepositories("");
            items.add(pass("令牌有效、能读代码库", "看到 " + repos.size() + " 个代码库"));
            return true;
        } catch (YunxiaoException e) {
            items.add(tokenFailure(e));
            return false;
        } catch (Exception e) {
            items.add(fail("令牌有效、能读代码库", e.getMessage(),
                    "先确认服务器能访问 " + yunxiaoProps.getDomain() + "（防火墙、DNS）"));
            return false;
        }
    }

    private void checkOpenRequests(List<Result> items, boolean canReadRepo, LinkedHashSet<String> repoIds) {
        if (!canReadRepo) {
            items.add(skip("能读合并请求", "上一步没通过，不再重复等超时"));
        } else if (repoIds.isEmpty()) {
            items.add(skip("能读合并请求", "没配仓库编号（走 Webhook 时确实不用配）。"
                    + "想验证的话，随便填一个到 mergebot.poll.repo-ids 再跑一次"));
        } else {
            String repoId = repoIds.iterator().next();
            try {
                int n = yunxiao.listOpenChangeRequests(repoId).size();
                items.add(pass("能读合并请求", "仓库 " + repoId + " 当前有 " + n + " 个待合并请求"));
            } catch (Exception e) {
                // 这里吞掉所有异常，不只 YunxiaoException：漏出去一个空指针，
                // 整组会被 safeGroup 换成一条"这组出错了"，后面的仓库校验和写权限
                // 两项就直接从报告里消失，人被指向一个不存在的 bug
                items.add(repoFailure("能读合并请求", repoId, e));
            }
        }
    }

    private Result repoIdsItem(boolean canReadRepo, LinkedHashSet<String> repoIds) {
        if (repoIds.isEmpty()) {
            return skip("仓库编号有效", "没配仓库编号，跳过");
        }
        if (!canReadRepo) {
            return skip("仓库编号有效", "上一步没通过，跳过");
        }
        return checkRepoIds(repoIds);
    }

    private Result writePermissionResult() {
        return warn("合并 / 关闭的写权限", "这个没法自动验证 —— 只有真合一次才知道，"
                        + "我不会为了凑一个「全通过」去动你的仓库",
                "找个测试仓库、随便开一个合并请求，在飞书卡片上点一次「合并」。"
                        + "报 403 说明令牌少了「合并请求 读+写」里的写权限，"
                        + "去云效 → 头像 → 个人设置 → 个人访问令牌 → 编辑该令牌补上（令牌值不变，不用重启）");
    }

    /**
     * 把云效失败翻译成"该去改什么"。
     *
     * 判定依据是异常带来的 HTTP 状态码，**不再去 message 里找 "HTTP 401"**：
     * 字符串匹配要求云效的错误文案一个字都不能变，而且别处（卡片操作那一路）
     * 已经改成看状态码了，留两套标准迟早分叉——到时候自检说"令牌好的"、
     * 点按钮却提示"令牌失效"，人只能两边都不信。
     */
    private Result tokenFailure(YunxiaoException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        int status = e.getHttpStatus();
        if (status == HttpStatus.UNAUTHORIZED.value()) {
            return fail("令牌有效、能读代码库", "401：令牌无效或已过期",
                    "云效个人访问令牌默认 7 天过期。去云效 → 右上角头像 → 个人设置 → "
                            + "个人访问令牌，看这条是不是已过期，重新生成后填进 yunxiao.token 并重启");
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return fail("令牌有效、能读代码库", "403：令牌有效，但少了代码仓库的读权限",
                    "去云效 → 头像 → 个人设置 → 个人访问令牌 → 编辑这条令牌，勾上"
                            + "「代码管理 → 代码仓库 → 只读」和「代码管理 → 合并请求 → 读+写」。"
                            + "令牌值不变，改完立即生效，不用重启");
        }
        if (status == HttpStatus.NOT_FOUND.value()) {
            return fail("令牌有效、能读代码库", "404：接口地址不对",
                    "检查 yunxiao.domain 是不是 https://openapi-rdc.aliyuncs.com，"
                            + "以及 org-id 是否填了组织 ID（中心版必须带）");
        }
        // 不是 HTTP 层失败（网络不通、返回内容解析不了）或状态码没带上来：原样展示
        return fail("令牌有效、能读代码库", msg,
                "先确认服务器能访问 " + yunxiaoProps.getDomain() + "（防火墙、DNS、代理）");
    }

    private Result checkRepoIds(LinkedHashSet<String> repoIds) {
        StringBuilder ok = new StringBuilder();
        List<String> bad = new ArrayList<>();
        int n = 0;
        String networkDown = null;

        for (String id : repoIds) {
            if (n++ >= MAX_REPO_PROBE) {
                break;
            }
            try {
                ok.append(id).append("=").append(yunxiao.probeRepository(id)).append("  ");
            } catch (Exception e) {
                if (isNetworkFailure(e)) {
                    // 第一个仓库就超时，说明是整体网络不通。接着探剩下几个只会再各等
                    // 20 秒（读超时），把浏览器一路拖到网关超时（Nginx 默认 60 秒），
                    // 用户看到的是 504 而不是这份报告 —— 那等于自检自己废掉了。
                    networkDown = e.getMessage();
                    break;
                }
                bad.add(id + "（" + shortReason(e) + "）");
            }
        }

        if (networkDown != null) {
            return fail("仓库编号有效", "网络不通，没法验证：" + networkDown,
                    "先确认服务器能访问 " + yunxiaoProps.getDomain()
                            + "（防火墙、DNS、代理）。和上面「令牌」那项一起看");
        }
        if (bad.isEmpty()) {
            return pass("仓库编号有效", ok.toString().trim()
                    + (repoIds.size() > MAX_REPO_PROBE ? "（只验了前 " + MAX_REPO_PROBE + " 个）" : ""));
        }
        return fail("仓库编号有效", "查不到的：" + String.join("、", bad)
                        + (ok.length() > 0 ? "；正常的：" + ok.toString().trim() : ""),
                "编号写错或者令牌没有这个仓库的权限。拿正确编号：调 /test/repos?name=仓库名，"
                        + "返回里的 repoId 就是。注意新版云效页面的地址栏已经不带仓库编号了");
    }

    /**
     * 连不上、超时、DNS 失败归这一类；带 HTTP 状态码的是业务失败，不该短路。
     *
     * 看的是异常的类别，不再去 message 里找"网络或超时"四个字——
     * 那句话是 YunxiaoClient 自己拼的，谁改了措辞这里就静默失效。
     */
    private boolean isNetworkFailure(Throwable e) {
        return e instanceof YunxiaoException && ((YunxiaoException) e).isServiceUnavailable();
    }

    private Result repoFailure(String title, String repoId, Throwable e) {
        int status = httpStatusOf(e);
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (status == HttpStatus.NOT_FOUND.value()) {
            return fail(title, "仓库 " + repoId + " 不存在，或者令牌看不到它",
                    "用 /test/repos?name=仓库名 反查正确编号");
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return fail(title, "仓库 " + repoId + " 没权限",
                    "去云效个人访问令牌里补「合并请求 读+写」权限");
        }
        return fail(title, "仓库 " + repoId + "：" + msg, "按提示内容排查网络或令牌");
    }

    /**
     * 取异常带的 HTTP 状态码；不是云效异常、或失败不在 HTTP 层（网络不通、返回内容解析不了）时返回 0。
     */
    private int httpStatusOf(Throwable e) {
        return e instanceof YunxiaoException ? ((YunxiaoException) e).getHttpStatus() : 0;
    }

    /** 轮询配置 + yunxiao.repos 里出现的所有仓库编号，去重 */
    private LinkedHashSet<String> configuredRepoIds() {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (pollProps.getRepoIds() != null) {
            ids.addAll(pollProps.getRepoIds());
        }
        if (yunxiaoProps.getRepos() != null) {
            ids.addAll(yunxiaoProps.getRepos().values());
        }
        ids.removeIf(s -> !StringUtils.hasText(s));
        return ids;
    }

    /**
     * 每个仓库一行短结论。一眼能看出"是不存在、没权限，还是别的原因"。
     */
    private String shortReason(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (!StringUtils.hasText(msg)) {
            return "查不到";
        }
        int status = httpStatusOf(e);
        if (status == HttpStatus.NOT_FOUND.value()) {
            return "不存在或没权限";
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return "没权限";
        }
        return msg.length() > 40 ? msg.substring(0, 40) + "…" : msg;
    }

    private boolean filled(String value) {
        return !Texts.isPlaceholder(value);
    }
}
