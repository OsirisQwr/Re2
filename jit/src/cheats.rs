//! In-game cheats: intercept RE Engine methods at function entry (game files are never modified).
//! Addresses come from the game's own type database (TDB v66), filled in by the engine at run time.
use crate::cpu::SeCpu;
use core::sync::atomic::{AtomicU32, AtomicU64, Ordering::Relaxed};

pub const GOD_MODE: u32 = 1;
pub const INFINITE_AMMO: u32 = 2;
pub const ONE_HIT_KILL: u32 = 4;
pub const FILL_999: u32 = 8;

const TDB_RVA: u64 = 0x4C1_6ED0;
const METHODS: u64 = 0x67_1440;
const NUM_METHODS: u32 = 378_302;
/// (cheat bit, TDB method index). Each takes one int argument, which arrives in R8.
const HOOKS: [(u32, u64); 3] = [
    (GOD_MODE | ONE_HIT_KILL, 153_352),     // app.ropeway.survivor.SurvivorCondition.addDamageHitPoint
    (INFINITE_AMMO | FILL_999, 159_032),
    (ONE_HIT_KILL, 100_819), // app.ropeway.HitPointController.addDamage // app.ropeway.inventory.Slot.reduce
];

static FLAGS: AtomicU32 = AtomicU32::new(0);
static TDB: AtomicU64 = AtomicU64::new(0);
static HITS: [AtomicU32; 3] = [AtomicU32::new(0), AtomicU32::new(0), AtomicU32::new(0)];

/// Accept only the exe these indices were read from.
pub unsafe fn init(image_base: u64, image_size: usize) {
    TDB.store(0, Relaxed);
    if (image_size as u64) < TDB_RVA + METHODS + NUM_METHODS as u64 * 32 {
        return;
    }
    let p = (image_base + TDB_RVA) as *const u32;
    let ok = p.read_unaligned() == u32::from_le_bytes(*b"TDB\0")
        && p.add(1).read_unaligned() == 66
        && p.add(4).read_unaligned() == NUM_METHODS;
    if ok {
        TDB.store(image_base + TDB_RVA, Relaxed);
    }
    eprintln!("[cheat] type database {}", if ok { "found" } else { "NOT matching, cheats disabled" });
}

unsafe fn address(tdb: u64, method: u64) -> u64 {
    ((tdb + METHODS + method * 32 + 24) as *const u64).read_unaligned()
}

#[inline(always)]
pub unsafe fn on_enter(c: *mut SeCpu, target: u64) {
    let flags = FLAGS.load(Relaxed);
    if flags != 0 {
        apply(c, target, flags);
    }
}

#[inline(never)]
unsafe fn apply(c: *mut SeCpu, target: u64, flags: u32) {
    let tdb = TDB.load(Relaxed);
    if tdb == 0 {
        return;
    }
    for (i, &(bit, method)) in HOOKS.iter().enumerate() {
        if flags & bit != 0 && target == address(tdb, method) {
            let amount = (*c).r[8] as u32 as i32;
            (*c).r[8] = match i {
                // one-hit kill also protects the player, whose damage may pass through addDamage
                0 => 0,
                1 if flags & FILL_999 != 0 && amount > 0 => -999i32 as u32 as u64, // consuming adds instead
                1 if flags & INFINITE_AMMO != 0 => 0,
                2 if amount > 0 => 999_999,
                _ => (*c).r[8],
            };
            HITS[i].fetch_add(1, Relaxed);
        }
    }
}

#[no_mangle]
pub extern "C" fn w64_cheat_set(flags: u32) {
    FLAGS.store(flags, Relaxed);
}

/// Times hook `i` fired; -1 = address not available (wrong exe or game not loaded yet).
#[no_mangle]
pub unsafe extern "C" fn w64_cheat_status(i: u32) -> i32 {
    let tdb = TDB.load(Relaxed);
    match HOOKS.get(i as usize) {
        Some(&(_, m)) if tdb != 0 && address(tdb, m) != 0 => HITS[i as usize].load(Relaxed) as i32,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// RE2_EXE=/path/re2.exe cargo test cheats -- --nocapture
    #[test]
    fn hooks_fire_on_real_exe_layout() {
        let Ok(path) = std::env::var("RE2_EXE") else { return };
        let file = std::fs::read(path).unwrap();
        let u = |o: usize| u32::from_le_bytes(file[o..o + 4].try_into().unwrap()) as usize;
        let pe = u(0x3c);
        let sections = pe + 24 + (u(pe + 20) & 0xffff);
        let mut image = vec![0u8; u(pe + 24 + 56)];
        for i in 0..(u(pe + 6) & 0xffff) {
            let s = sections + i * 40;
            let (va, len, raw) = (u(s + 12), u(s + 16), u(s + 20));
            image[va..va + len].copy_from_slice(&file[raw..raw + len]);
        }
        let base = image.as_mut_ptr() as u64;
        unsafe {
            init(base, image.len());
            assert_eq!(w64_cheat_status(0), -1, "no address before the engine fills it in");
            for (i, &(_, m)) in HOOKS.iter().enumerate() {
                let p = (base + TDB_RVA + METHODS + m * 32 + 24) as *mut u64;
                p.write_unaligned(0x1_4000_2000 + i as u64);
            }
            let mut cpu: SeCpu = core::mem::zeroed();
            cpu.r[8] = 50;
            on_enter(&mut cpu, 0x1_4000_2000);
            assert_eq!(cpu.r[8], 50, "cheats off");
            w64_cheat_set(GOD_MODE);
            on_enter(&mut cpu, 0x1_4000_2001);
            assert_eq!(cpu.r[8], 50, "ammo cheat still off");
            on_enter(&mut cpu, 0x1_4000_2000);
            assert_eq!((cpu.r[8], w64_cheat_status(0)), (0, 1));
            w64_cheat_set(ONE_HIT_KILL);
            cpu.r[8] = 30;
            on_enter(&mut cpu, 0x1_4000_2000);
            assert_eq!(cpu.r[8], 0, "player protected");
            on_enter(&mut cpu, 0x1_4000_2002);
            assert_eq!(cpu.r[8], 0, "zero damage is not boosted");
            cpu.r[8] = 30;
            on_enter(&mut cpu, 0x1_4000_2002);
            assert_eq!(cpu.r[8], 999_999);
            w64_cheat_set(FILL_999 | INFINITE_AMMO);
            cpu.r[8] = 1;
            on_enter(&mut cpu, 0x1_4000_2001);
            assert_eq!(cpu.r[8] as u32 as i32, -999);
            w64_cheat_set(0);
        }
    }
}
