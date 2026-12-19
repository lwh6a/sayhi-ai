// 本机写入入口使用。只读报告不会加载此模块。
import {randomUUID} from "node:crypto";
import {closeSync, fsyncSync, linkSync, lstatSync, openSync, readFileSync, unlinkSync, writeFileSync} from "node:fs";
import {join} from "node:path";
import {UUID} from "./handoff-evidence.mjs";

const LOCK_FILE = "handoff-lock.json";

// 同目录先写满临时文件，再以硬链接发布。目标已经存在时 linkSync 会拒绝覆盖。
export function saveExclusive(path, value) {
    const text = typeof value === "string" ? value : JSON.stringify(value, null, 2) + "\n";
    const temp = path + "." + randomUUID() + ".tmp";
    const fd = openSync(temp, "wx", 0o600);
    try {
        try {
            writeFileSync(fd, text);
            fsyncSync(fd);
        } finally {
            closeSync(fd);
        }
        linkSync(temp, path);
    } finally {
        unlinkSync(temp);
    }
}

function readLock(path) {
    if (!lstatSync(path).isFile()) throw new Error("执行锁不是普通文件，须人工核对");
    return JSON.parse(readFileSync(path, "utf8"));
}

export async function withRunLock(records, runId, action) {
    const path = join(records, LOCK_FILE);
    const lock = {runId, lockId:randomUUID(), pid:process.pid, createdAt:new Date().toISOString()};
    try {
        saveExclusive(path, lock);
    } catch (error) {
        if (error.code !== "EEXIST") throw error;
        throw new Error("本轮已被占用，未排队。请查阅 handoff-report.mjs 并核对持锁进程。");
    }
    try {
        return await action();
    } finally {
        try {
            const current = readLock(path);
            if (current.runId === runId && current.lockId === lock.lockId && current.pid === process.pid) {
                unlinkSync(path);
            }
        } catch {
            console.error("未能确认执行锁已释放，请先核对报告。");
        }
    }
}

function verifyStaleLock(path, runId, lockId) {
    const lock = readLock(path);
    if (!UUID.test(lockId) || lock.runId !== runId || lock.lockId !== lockId) {
        throw new Error("锁编号与当前任务不符");
    }
    if (!Number.isSafeInteger(lock.pid) || lock.pid <= 0) throw new Error("持锁进程号无效");
    try {
        process.kill(lock.pid, 0);
    } catch (error) {
        if (error.code === "ESRCH") return lock;
    }
    throw new Error("持锁进程仍在运行或无法确认已结束，不能解除占用");
}

// 人工解锁先独占保存操作记录，再核对同一把锁。不能以锁的年龄推断调用已经结束。
export function unlockRun(records, runId, lockId) {
    const path = join(records, LOCK_FILE);
    const lock = verifyStaleLock(path, runId, lockId);
    saveExclusive(join(records, "unlock-" + lockId + ".json"), {
        runId, lockId, pid:lock.pid, createdAt:lock.createdAt, unlockedAt:new Date().toISOString()
    });
    verifyStaleLock(path, runId, lockId);
    unlinkSync(path);
}
