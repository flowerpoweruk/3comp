//! Azahar's compressed dumps (.zcci, .zcia, .zcxi): a 0x20-byte "Z3DS" header, optional
//! metadata, then the plain dump in Zstandard's seekable format, which is independent frames with
//! a table of their sizes in a skippable frame at the end. Written from Azahar's description of
//! the header (common/file_derived.h) and zstd's seekable format document. Little-endian.
//!
//! Such a file is never played as it is. Setup writes the plain dump out (read_at), and to say
//! which title it is, only the frames its headers lie in are decompressed (Title::identify).

use memmap2::{MmapMut, MmapOptions};
use ruzstd::decoding::FrameDecoder;

use crate::exefs::{self, ExeFs};
use crate::ncch::NcchHeader;
use crate::ncsd::Ncsd;
use crate::reader::Reader;
use crate::romfs::{self, Level3Header, RomFs};
use crate::{Cia, FsError, RomImage};

const MAGIC: &[u8; 4] = b"Z3DS";
const VERSION: u8 = 1;
const HEADER_SIZE: usize = 0x20;
/// ends a seek table, and so a file that has one.
const SEEKABLE_MAGIC: u32 = 0x8F92_EAB1;
const SKIPPABLE_MAGIC: u32 = 0x184D_2A5E;
/// the frame count, the descriptor and SEEKABLE_MAGIC.
const FOOTER_SIZE: usize = 9;
const CHECKSUMS: u8 = 0x80;
const RESERVED: u8 = 0x7C;

/// twice the largest 3DS cartridge.
const MAX_DUMP_BYTES: u64 = 8 << 30;
/// Azahar writes 256 KiB frames, 32 MiB ones for a CIA.
const MAX_FRAME_BYTES: u32 = 64 << 20;
/// MAX_DUMP_BYTES in frames of 8 KiB, so the table stays small in memory.
const MAX_FRAMES: u32 = 1 << 20;

/// what of a dump's start holds the NCSD or CIA headers, a TMD with them.
const HEAD_BYTES: u64 = 1 << 20;
/// the NCCH header and the exheader, and an IVFC header as RomFs::parse reads it.
const BLOCK_BYTES: u64 = 0x1000;
/// the most that saying which title a file is may decompress: .code is in it.
const MAX_HEADER_BYTES: u64 = 256 << 20;

/// whether data is a compressed dump.
pub fn detect(data: &[u8]) -> bool {
    data.starts_with(MAGIC)
}

struct Frame {
    /// where it is in the file.
    at: usize,
    packed: usize,
    /// where what it holds is in the dump.
    start: u64,
    size: u32,
}

/// an opened compressed dump. reading it decompresses the frames read.
pub struct Z3ds {
    image: RomImage,
    frames: Vec<Frame>,
    len: u64,
    decoder: FrameDecoder,
    /// the frame read_at decompressed last, and which one it is.
    cache: Vec<u8>,
    cached: Option<usize>,
}

fn bad(problem: impl Into<String>) -> FsError {
    FsError::BadZ3ds(problem.into())
}

impl Z3ds {
    /// checks the header and the seek table. the frames themselves are checked as they are read.
    pub fn open(image: RomImage) -> Result<Z3ds, FsError> {
        let (frames, len) = index(image.data())?;
        let mut decoder = FrameDecoder::new();
        decoder.set_max_window_size(MAX_FRAME_BYTES.into());
        Ok(Z3ds { image, frames, len, decoder, cache: Vec::new(), cached: None })
    }

    /// the size of the plain dump.
    pub fn len(&self) -> u64 {
        self.len
    }

    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    /// fills out with the plain dump from offset on. how much there was: less than out holds only
    /// at the dump's end.
    pub fn read_at(&mut self, offset: u64, out: &mut [u8]) -> Result<usize, FsError> {
        let mut done = 0;
        let mut index = self.frame_at(offset);
        while done < out.len() && index < self.frames.len() {
            if self.cached != Some(index) {
                self.cached = None;
                let mut cache = std::mem::take(&mut self.cache);
                cache.resize(self.frames[index].size as usize, 0);
                let result = self.decompress(index, &mut cache);
                self.cache = cache;
                result?;
                self.cached = Some(index);
            }
            let skip = (offset + done as u64 - self.frames[index].start) as usize;
            let count = (out.len() - done).min(self.cache.len() - skip);
            out[done..done + count].copy_from_slice(&self.cache[skip..skip + count]);
            done += count;
            index += 1;
        }
        Ok(done)
    }

    /// the first frame that holds anything at offset or after it.
    fn frame_at(&self, offset: u64) -> usize {
        self.frames.partition_point(|frame| frame.start + u64::from(frame.size) <= offset)
    }

    /// writes frame index to out, which is the size the seek table says it has.
    fn decompress(&mut self, index: usize, out: &mut [u8]) -> Result<(), FsError> {
        let frame = &self.frames[index];
        let packed = &self.image.data()[frame.at..frame.at + frame.packed];
        let written = self.decoder.decode_all(packed, out).map_err(|e| bad(format!("frame {index} can't be decompressed: {e}")))?;
        if written != out.len() {
            return Err(bad(format!("frame {index} holds {written} bytes, the seek table says {}", out.len())));
        }
        Ok(())
    }

    /// the dump with only what Title::from_rom and Dlc::from_rom read of it, the rest zero:
    /// enough to say which title it is, never to play it.
    pub(crate) fn headers(mut self) -> Result<RomImage, FsError> {
        let len = usize::try_from(self.len).map_err(|_| bad("the dump is too large for this device"))?;
        // pages nothing is written to take no memory
        let map = MmapOptions::new().len(len).no_reserve_swap().map_anon()?;
        let path = self.image.path.clone();
        let loaded = vec![false; self.frames.len()];
        let mut sparse = Sparse { dump: &mut self, map, loaded, bytes: 0 };
        sparse.load_headers()?;
        let map = sparse.map.make_read_only()?;
        let len = map.len();
        Ok(RomImage { path, map, start: 0, len })
    }
}

/// where the frames are and the size of the dump they make up, from a file's header and seek table.
fn index(data: &[u8]) -> Result<(Vec<Frame>, u64), FsError> {
    if data.len() < HEADER_SIZE {
        return Err(bad(format!("the file is {} bytes, shorter than its header", data.len())));
    }
    let header = Reader::new(data);
    header.magic(0, MAGIC)?;
    let (version, header_size, metadata_size) = (header.u8(8)?, header.u16(0xA)?, header.u32(0xC)?);
    let (stream_size, len) = (header.u64(0x10)?, header.u64(0x18)?);
    if version != VERSION {
        return Err(bad(format!("version {version} of the format, not {VERSION}")));
    }
    if usize::from(header_size) < HEADER_SIZE {
        return Err(bad(format!("a header of {header_size} bytes")));
    }
    if len == 0 || len > MAX_DUMP_BYTES {
        return Err(bad(format!("it says it holds {len} bytes")));
    }
    let stream_at = u64::from(header_size) + u64::from(metadata_size);
    let end = stream_at.checked_add(stream_size).ok_or_else(|| bad("its size overflows"))?;
    if end != data.len() as u64 {
        return Err(bad(format!("the file is {} bytes, its header says {end}: it is cut short or has been changed", data.len())));
    }
    // end is the file's length, so both fit in usize
    let stream = &data[stream_at as usize..];

    let footer_at = stream.len().checked_sub(FOOTER_SIZE).ok_or_else(|| bad("no room for a seek table"))?;
    let footer = Reader::new(stream).at(footer_at)?;
    let (count, descriptor) = (footer.u32(0)?, footer.u8(4)?);
    if footer.u32(5)? != SEEKABLE_MAGIC {
        return Err(bad("no seek table at the end"));
    }
    if descriptor & RESERVED != 0 {
        return Err(bad(format!("a seek table of an unknown kind ({descriptor:#04X})")));
    }
    if count > MAX_FRAMES {
        return Err(bad(format!("{count} frames")));
    }
    let entry_size = if descriptor & CHECKSUMS != 0 { 12 } else { 8 };
    let entries_size = count as usize * entry_size;
    let table_at = footer_at.checked_sub(8 + entries_size).ok_or_else(|| bad(format!("no room for a table of {count} frames")))?;
    let table = Reader::new(stream).at(table_at)?;
    if table.u32(0)? != SKIPPABLE_MAGIC || table.u32(4)? as usize != entries_size + FOOTER_SIZE {
        return Err(bad("the seek table's frame header doesn't match its footer"));
    }

    let mut frames = Vec::with_capacity(count as usize);
    let (mut at, mut start) = (0usize, 0u64);
    for i in 0..count as usize {
        let packed = table.u32(8 + i * entry_size)? as usize;
        let size = table.u32(8 + i * entry_size + 4)?;
        if size > MAX_FRAME_BYTES {
            return Err(bad(format!("frame {i} of {size} bytes, more than {MAX_FRAME_BYTES}")));
        }
        if packed > table_at - at {
            return Err(bad(format!("frame {i} runs into the seek table")));
        }
        frames.push(Frame { at: stream_at as usize + at, packed, start, size });
        at += packed;
        start += u64::from(size);
    }
    if at != table_at {
        return Err(bad(format!("the frames take {at} bytes, {table_at} are before the seek table")));
    }
    if start != len {
        return Err(bad(format!("the frames hold {start} bytes, the header says {len}")));
    }
    Ok((frames, len))
}

/// a dump being decompressed only where it is read.
struct Sparse<'a> {
    dump: &'a mut Z3ds,
    map: MmapMut,
    loaded: Vec<bool>,
    bytes: u64,
}

impl Sparse<'_> {
    /// decompresses what holds size bytes at offset, as far as the dump goes.
    fn load(&mut self, offset: u64, size: u64) -> Result<(), FsError> {
        let end = offset.saturating_add(size).min(self.dump.len);
        for index in self.dump.frame_at(offset)..self.dump.frames.len() {
            let Frame { start, size, .. } = self.dump.frames[index];
            if start >= end {
                break;
            }
            if std::mem::replace(&mut self.loaded[index], true) {
                continue;
            }
            self.bytes += u64::from(size);
            if self.bytes > MAX_HEADER_BYTES {
                return Err(bad(format!("its headers span more than {} MiB", MAX_HEADER_BYTES >> 20)));
            }
            // the frames add up to the map's length
            let start = start as usize;
            self.dump.decompress(index, &mut self.map[start..start + size as usize])?;
        }
        Ok(())
    }

    /// what has been loaded from offset on, none past the dump's end.
    fn from(&self, offset: u64) -> Option<&[u8]> {
        self.map.get(usize::try_from(offset).ok()?..)
    }

    /// loads what Title::from_rom and Dlc::from_rom read. where something doesn't parse it stops,
    /// and they say what is wrong with it.
    fn load_headers(&mut self) -> Result<(), FsError> {
        self.load(0, HEAD_BYTES)?;
        let ncch = if Ncsd::detect(&self.map) {
            Ncsd::parse(&self.map).and_then(|ncsd| ncsd.executable_partition()).ok().map(|partition| partition.offset)
        } else if Cia::detect(&self.map) {
            Cia::read(&self.map).ok().and_then(|cia| cia.executable()).map(|(offset, _)| offset)
        } else {
            Some(0)
        };
        let Some(ncch) = ncch else { return Ok(()) };
        self.load(ncch, BLOCK_BYTES)?;
        let Some(header) = self.from(ncch).and_then(|data| NcchHeader::parse(data).ok()) else {
            return Ok(());
        };

        // the ExeFS: its header and what the stored hash covers, then each file, the icon and
        // .code among them
        let exefs = ncch.saturating_add(header.exefs_offset);
        self.load(exefs, exefs::HEADER_SIZE.max(header.exefs_hash_size))?;
        if let Some(files) = self.from(exefs).and_then(|data| ExeFs::parse(data).ok()) {
            for file in files.entries {
                self.load(exefs.saturating_add(exefs::HEADER_SIZE).saturating_add(file.offset), file.size)?;
            }
        }

        if !header.has_romfs() {
            return Ok(());
        }
        let romfs = ncch.saturating_add(header.romfs_offset);
        self.load(romfs, BLOCK_BYTES.max(header.romfs_hash_size))?;
        let Some(level3) = self.from(romfs).and_then(|data| RomFs::level3_offset(data).ok()) else {
            return Ok(());
        };
        let level3 = romfs.saturating_add(level3);
        self.load(level3, romfs::LEVEL3_HEADER_SIZE.into())?;
        let Some(tables) = self.from(level3).and_then(|data| Level3Header::read(&Reader::new(data)).ok()) else {
            return Ok(());
        };
        for (at, size) in [(tables.dir_meta_offset, tables.dir_meta_size), (tables.file_meta_offset, tables.file_meta_size)] {
            if size <= romfs::MAX_META_BYTES {
                self.load(level3.saturating_add(at.into()), size.into())?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{cci, cia, ncch, write, z3ds};
    use crate::{Dlc, Title, Update};

    const GAME: u64 = 0x0004_0000_00AB_CD00;
    const DLC: u64 = 0x0004_008C_00AB_CD00;
    /// small frames, so a fake dump spans many and ends in a short one.
    const FRAME: usize = 0x1000;
    /// .code past the start that is always decompressed (HEAD_BYTES), so the rest of the ExeFS
    /// and the RomFS after it are only there when they are looked for.
    const CODE: usize = 0x18_0200;

    fn open(test: &str, name: &str, data: &[u8]) -> Result<Z3ds, FsError> {
        let path = write(test, name, data);
        let dump = RomImage::open(&path).and_then(Z3ds::open);
        std::fs::remove_file(path).ok();
        dump
    }

    /// the whole dump as setup writes it out, a buffer at a time that no frame fits.
    fn plain(dump: &mut Z3ds) -> Result<Vec<u8>, FsError> {
        let (mut out, mut buffer) = (Vec::new(), [0; 0x333]);
        loop {
            match dump.read_at(out.len() as u64, &mut buffer)? {
                0 => return Ok(out),
                read => out.extend_from_slice(&buffer[..read]),
            }
        }
    }

    /// enough files that the RomFS's tables run past the block its header is in.
    fn game() -> Vec<u8> {
        let names: Vec<String> = (0..200).map(|i| format!("many/{i:03}.bin")).collect();
        let mut files: Vec<(&str, &[u8])> = names.iter().map(|name| (name.as_str(), &b"x"[..])).collect();
        files.extend([("a/b.bin", &[1; 0x2100][..]), ("c.bin", b"c")]);
        ncch(GAME, Some(&vec![7; CODE]), &files)
    }

    #[test]
    fn a_compressed_dump_opens_as_its_plain_file() {
        let images = [("cxi", game()), ("cci", cci(&game())), ("cia", cia(GAME, 1, &[(0, Some(&game()))]))];
        for (kind, image) in images {
            let packed = z3ds(&image, FRAME);
            let mut dump = open("z3ds-open", kind, &packed).unwrap();
            assert_eq!(dump.len(), image.len() as u64, "{kind}");
            assert_eq!(plain(&mut dump).unwrap(), image, "{kind}");

            let path = write("z3ds-open", kind, &packed);
            let title = Title::identify(RomImage::open(&path).unwrap()).unwrap();
            assert_eq!(title.program_id(), GAME, "{kind}");
            assert_eq!(title.code().unwrap(), vec![7; CODE], "{kind}");
            let romfs = title.romfs.as_ref().unwrap();
            assert_eq!(romfs.lookup("a/b.bin").unwrap().data_size, 0x2100, "{kind}");
            assert_eq!(romfs.lookup("many/199.bin").unwrap().data_size, 1, "{kind}");
            assert!(matches!(Title::load(&path), Err(FsError::Compressed)), "{kind}: it is not played as it is");
            std::fs::remove_file(path).unwrap();
        }
    }

    #[test]
    fn compressed_dlc_is_identified() {
        let content = ncch(DLC, None, &[("quests/1.bin", b"one")]);
        let path = write("z3ds-dlc", "dlc", &z3ds(&cia(DLC, 3, &[(0, Some(&content))]), FRAME));
        assert_eq!(Dlc::identify(RomImage::open(&path).unwrap()).unwrap().title_id, DLC);
        assert!(matches!(Dlc::load(&path), Err(FsError::Compressed)));
        assert!(matches!(Update::load(&path), Err(FsError::Compressed)));
        std::fs::remove_file(path).unwrap();
    }

    /// the header and seek table catch a file cut anywhere.
    #[test]
    fn a_cut_file_is_refused() {
        let packed = z3ds(&game(), FRAME);
        let len = packed.len();
        for cut in [4, 0x1F, 0x20, 0x30, len / 2, len - 40, len - 9, len - 1] {
            let result = open("z3ds-cut", &cut.to_string(), &packed[..cut]).map(|_| ());
            assert!(matches!(result, Err(FsError::BadZ3ds(_))), "cut at {cut}: {result:?}");
        }
        let longer = [packed, vec![0]].concat();
        assert!(matches!(open("z3ds-cut", "longer", &longer), Err(FsError::BadZ3ds(_))));
    }

    #[test]
    fn a_damaged_file_is_refused() {
        let image = game();
        let packed = z3ds(&image, FRAME);
        let count = image.len().div_ceil(FRAME);
        let end = packed.len();
        let table = end - FOOTER_SIZE - count * 8 - 8;
        let stream = HEADER_SIZE + u32::from_le_bytes(packed[0xC..0x10].try_into().unwrap()) as usize;
        let damage: [(&str, usize, &[u8]); 14] = [
            ("version", 8, &[2]),
            ("header size", 0xA, &[0x10, 0]),
            ("metadata size", 0xC, &[0xFF; 4]),
            ("stream size", 0x10, &[0xFF; 8]),
            ("dump size", 0x18, &[0; 8]),
            ("huge dump size", 0x18, &[0xFF; 8]),
            ("footer magic", end - 4, &[0; 4]),
            ("descriptor", end - 5, &[0x04]),
            ("frame count", end - FOOTER_SIZE, &[0xFF; 4]),
            ("one frame fewer", end - FOOTER_SIZE, &(count as u32 - 1).to_le_bytes()),
            ("table header", table, &[0; 4]),
            ("packed size", table + 8, &[0xFF; 4]),
            ("huge frame", table + 12, &[0xFF; 4]),
            ("frame sizes that don't add up", table + 12, &[1, 0, 0, 0]),
        ];
        for (what, at, bytes) in damage {
            let mut broken = packed.clone();
            broken[at..at + bytes.len()].copy_from_slice(bytes);
            let result = open("z3ds-damaged", what, &broken).map(|_| ());
            assert!(matches!(result, Err(FsError::BadZ3ds(_))), "{what}: {result:?}");
        }

        // a frame is checked as it is read: one that is no frame, and two whose sizes are
        // swapped between them, so each holds more or less than the table says
        let mut broken = packed.clone();
        broken[stream] ^= 0xFF;
        let mut dump = open("z3ds-damaged", "frame magic", &broken).unwrap();
        assert!(matches!(plain(&mut dump), Err(FsError::BadZ3ds(_))));
        let path = write("z3ds-damaged", "identify", &broken);
        assert!(matches!(Title::identify(RomImage::open(&path).unwrap()), Err(FsError::BadZ3ds(_))));
        std::fs::remove_file(path).unwrap();

        for (what, first, second) in [("more", FRAME - 1, FRAME + 1), ("less", FRAME + 1, FRAME - 1)] {
            let mut broken = packed.clone();
            broken[table + 12..table + 16].copy_from_slice(&(first as u32).to_le_bytes());
            broken[table + 20..table + 24].copy_from_slice(&(second as u32).to_le_bytes());
            let mut dump = open("z3ds-damaged", what, &broken).unwrap();
            assert!(matches!(plain(&mut dump), Err(FsError::BadZ3ds(_))), "{what}");
        }
    }

    /// libzstd's own seekable compressor marks its checksums in the table, which makes its
    /// entries 12 bytes.
    #[test]
    fn a_seek_table_with_checksums_is_read() {
        let image = game();
        let mut packed = z3ds(&image, FRAME);
        let count = image.len().div_ceil(FRAME);
        let table = packed.len() - FOOTER_SIZE - count * 8 - 8;
        let entries: Vec<u8> = packed[table + 8..table + 8 + count * 8].chunks(8).flat_map(|entry| [entry, &[0; 4]].concat()).collect();
        packed.truncate(table + 4);
        packed.extend(((entries.len() + FOOTER_SIZE) as u32).to_le_bytes());
        packed.extend(entries);
        packed.extend((count as u32).to_le_bytes());
        packed.push(CHECKSUMS);
        packed.extend(SEEKABLE_MAGIC.to_le_bytes());
        let stream = HEADER_SIZE + u32::from_le_bytes(packed[0xC..0x10].try_into().unwrap()) as usize;
        let size = (packed.len() - stream) as u64;
        packed[0x10..0x18].copy_from_slice(&size.to_le_bytes());
        assert_eq!(plain(&mut open("z3ds-sums", "sums", &packed).unwrap()).unwrap(), image);
    }
}
