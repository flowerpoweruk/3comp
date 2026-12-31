//! The banner's own fragment lighting. Its CGFX carries the light, each material's light colours and the lookup
//! table, and zakuro-gpu's PICA lighting unit turns them into the combiners' primary and secondary fragment colours.
//! How material and light colours combine follows SPICA's renderer:
//! <https://github.com/gdkchan/SPICA/blob/master/SPICA.Rendering/Shaders/FragmentShaderGenerator.cs>.
//!
//! Only one point light with ambient lights, the first distribution table and highlight clamping are reproduced.
//! A banner using anything else (other light kinds, bump maps, fresnel, further tables, distance attenuation,
//! vertex or hemisphere lighting) keeps the baker's fixed light throughout.
//! The result is baked as the banner's camera sees it, so highlights do not move when the picker swings the model.
//! TODO(unknown): whether the HOME Menu adds light of its own; no hardware picture has been compared.

use std::collections::HashMap;
use zakuro_gpu::lighting::{self as pica, Lighting, Tables};
use zakuro_gpu::tev::TexEnv;
use super::{require, stage_registers, Camera, Reader, Result, STAGE_REGISTERS};

const FRAGMENT_LIGHT: u32 = 0x400000a2;
const AMBIENT_LIGHT: u32 = 0x40000422;
const POINT_LIGHT: u32 = 1;
// Light flags, as SPICA names them. TODO(unknown): every light seen has only bit 0 set here, even those that name a
// distance table, so neither bit has been seen at work.
const TWO_SIDED: u32 = 2;
const DISTANCE_ATTENUATION: u32 = 4;
// material flags
const FRAGMENT_LIT: u32 = 1;
const OTHER_LIGHTING: u32 = 0x0e;
// fragment lighting flags
const CLAMP_HIGHLIGHTS: u32 = 1;
const DISTRIBUTION0: u32 = 2;
// PICA register fields
const CONFIG0_CLAMP_HIGHLIGHTS: u32 = 1 << 27;
const CONFIG1_DISTRIBUTION0_OFF: u32 = 1 << 16;
const TABLE_NOT_ABSOLUTE: u32 = 2;

type Rgb = [u32; 3];

/// The scene's light and ambient light, and the eye they are seen from.
struct Rig { position: [f32; 3], two_sided: bool, ambient: Rgb, diffuse: Rgb, specular0: Rgb, specular1: Rgb, scene_ambient: Rgb, eye: [f32; 3] }

/// One material's lighting, ready to evaluate anywhere on its surface.
pub(super) struct Surface { lighting: Lighting, tables: Tables, eye: [f32; 3] }

impl Surface {
    /// The primary and secondary fragment colors at a point of the model with this unit normal.
    pub(super) fn colors(&self, position: [f32; 3], normal: [f32; 3]) -> ([f32; 4], [f32; 4]) {
        let view = std::array::from_fn(|i| self.eye[i] - position[i]);
        // the shortest turn of the surface's +z onto the normal, as the quaternion the vertex shader hands over
        let turn = if normal[2] > -0.999 { [-normal[1], normal[0], 0., 1. + normal[2]] } else { [1., 0., 0., 0.] };
        self.lighting.shade(&self.tables, turn, view, &[[0.; 4]; 4])
    }
}

/// The lit materials of each model, by material offset. Fails when any of the banner's lighting is beyond what is
/// reproduced here, so that one banner is never lit two ways.
pub(super) fn surfaces(common: &Reader, data: usize, models: &[(&Reader, usize)], camera: Option<&Camera>) -> Result<Vec<HashMap<usize, Surface>>> {
    let mut lit = vec![];
    for (model, &(r, m)) in models.iter().enumerate() {
        for (_, at) in r.dict(m + 0xbc)? {
            require(r.u(at + 0x18)? & OTHER_LIGHTING == 0, "vertex or hemisphere lighting")?;
            if reads_fragment_colors(r, at)? { lit.push((model, r, at)); }
        }
    }
    let mut surfaces: Vec<HashMap<usize, Surface>> = models.iter().map(|_| HashMap::new()).collect();
    if lit.is_empty() { return Ok(surfaces); }
    let rig = rig(common, data, camera)?;
    for (model, r, at) in lit {
        surfaces[model].insert(at, surface(r, at, common, data, &rig)?);
    }
    Ok(surfaces)
}

fn reads_fragment_colors(r: &Reader, material: usize) -> Result<bool> {
    let mut registers = [0u32; 0x200];
    for (stage, base) in STAGE_REGISTERS.into_iter().enumerate() {
        registers[base..base + 5].copy_from_slice(&stage_registers(r, material, stage)?);
    }
    Ok(TexEnv::read(&registers).reads_lighting())
}

fn rgb(r: &Reader, at: usize) -> Result<Rgb> {
    let bytes = r.bytes(at, 3)?;
    Ok(std::array::from_fn(|i| bytes[i] as u32))
}

/// A material color times a light color, both with 255 for one.
fn product(a: Rgb, b: Rgb) -> Rgb { std::array::from_fn(|i| (a[i] * b[i] + 127) / 255) }

fn rig(r: &Reader, data: usize, camera: Option<&Camera>) -> Result<Rig> {
    let eye = camera.ok_or("lit banner without a camera")?.position;
    let mut point = None;
    let mut scene_ambient = [0; 3];
    for (_, at) in r.dict(data + 8 + 6 * 8)? {
        if r.u(at + 0xb4)? == 0 { continue; }
        match r.u(at)? {
            AMBIENT_LIGHT => {
                let color = rgb(r, at + 0xc8)?;
                scene_ambient = std::array::from_fn(|i| (scene_ambient[i] + color[i]).min(255));
            }
            FRAGMENT_LIGHT => {
                require(point.is_none(), "several lights")?;
                require(r.u(at + 0xb8)? == POINT_LIGHT, "light other than a point light")?;
                require(r.u(at + 0x130)? & DISTANCE_ATTENUATION == 0, "distance attenuation")?;
                require(r.u(at + 0x11c)? == 0, "spot light table")?;
                point = Some(at);
            }
            _ => return Err("vertex or hemisphere light".into()),
        }
    }
    let at = point.ok_or("no fragment light")?;
    Ok(Rig {
        position: r.floats(at + 0x48)?,
        two_sided: r.u(at + 0x130)? & TWO_SIDED != 0,
        ambient: rgb(r, at + 0xfc)?,
        diffuse: rgb(r, at + 0x100)?,
        specular0: rgb(r, at + 0x104)?,
        specular1: rgb(r, at + 0x108)?,
        scene_ambient,
        eye,
    })
}

/// Three 10-bit fields where 255 stands for one.
fn color_register(c: Rgb) -> u32 { c[0] << 20 | c[1] << 10 | c[2] }

/// A PICA 16-bit float: sign, 5-bit exponent, 10-bit mantissa.
fn half_float(value: f32) -> Result<u32> {
    let bits = value.to_bits();
    let exponent = ((bits >> 23) & 0xff) as i32 - 127 + 15;
    if exponent <= 0 { return Ok(0); }
    require(exponent < 31, "light position out of range")?;
    Ok((bits >> 31) << 15 | (exponent as u32) << 10 | (bits >> 13) & 0x3ff)
}

/// The material's own registers: its colors against the light's, and its distribution table.
fn surface(r: &Reader, material: usize, common: &Reader, data: usize, rig: &Rig) -> Result<Surface> {
    require(r.u(material + 0x18)? & FRAGMENT_LIT != 0, "fragment colors read without fragment lighting")?;
    let fs = r.ptr(material + 0x288)?;
    let flags = r.u(fs + 16)?;
    require(flags & !(CLAMP_HIGHLIGHTS | DISTRIBUTION0) == 0, "lighting table other than the first distribution")?;
    require(r.u(fs + 20)? == 0, "translucent lighting layers")?;
    require(r.u(fs + 24)? == 0, "fresnel")?;
    require(r.u(fs + 32)? == 0, "bump map")?;
    let [emission, ambient, diffuse, specular0, specular1] = [0, 4, 8, 12, 16].map(|offset| rgb(r, material + 0xd4 + offset));
    let ambient = ambient?;
    let global = product(ambient, rig.scene_ambient);
    let emission = emission?;

    let mut registers = [0u32; 0x200];
    registers[pica::REG_ENABLE] = 1;
    registers[pica::REG_CONFIG0] = if flags & CLAMP_HIGHLIGHTS != 0 { CONFIG0_CLAMP_HIGHLIGHTS } else { 0 };
    // every table, spot light, distance attenuation and shadow off; the first distribution is turned on below
    registers[pica::REG_CONFIG1] = u32::MAX;
    registers[pica::REG_GLOBAL_AMBIENT] = color_register(std::array::from_fn(|i| (emission[i] + global[i]).min(255)));
    let light = &mut registers[pica::REG_LIGHTS..pica::REG_LIGHTS + 0x10];
    light[0] = color_register(product(specular0?, rig.specular0));
    light[1] = color_register(product(specular1?, rig.specular1));
    light[2] = color_register(product(diffuse?, rig.diffuse));
    light[3] = color_register(product(ambient, rig.ambient));
    // the unit adds the fragment's view vector to this, which leaves fragment to light when it is eye to light
    let [x, y, z] = std::array::from_fn(|i| half_float(rig.position[i] - rig.eye[i]));
    light[4] = x? | y? << 16;
    light[5] = z?;
    light[9] = if rig.two_sided { TWO_SIDED } else { 0 };

    let mut tables = Tables::default();
    if flags & DISTRIBUTION0 != 0 {
        let lookup = r.ptr(r.ptr(fs + 40)? + 12)?;
        let (input, scale) = (r.u(lookup)?, r.u(lookup + 4)?);
        require(input <= 3, "spot light table input")?;
        require(matches!(scale, 0..=3 | 6 | 7), "unknown table scale")?;
        let reference = r.ptr(lookup + 8)?;
        let (set, name) = (r.string(r.ptr(reference + 4)?)?, r.string(r.ptr(reference + 8)?)?);
        let absolute = load_table(common, data, &set, &name, &mut registers, &mut tables)?;
        registers[pica::REG_CONFIG1] &= !CONFIG1_DISTRIBUTION0_OFF;
        registers[pica::REG_TABLE_INPUT] = input;
        registers[pica::REG_TABLE_SCALE] = scale;
        registers[pica::REG_TABLE_ABSOLUTE] = if absolute { 0 } else { TABLE_NOT_ABSOLUTE };
    }
    Ok(Surface { lighting: Lighting::read(&registers).ok_or("lighting off")?, tables, eye: rig.eye })
}

/// Runs the table's stored commands into the unit's first table, and says whether it is indexed by absolute value.
fn load_table(r: &Reader, data: usize, set: &str, name: &str, registers: &mut [u32], tables: &mut Tables) -> Result<bool> {
    let find = |entries: Vec<(String, usize)>, wanted: &str| entries.into_iter().find(|(n, _)| n == wanted).map(|(_, at)| at);
    let set = find(r.dict(data + 8 + 2 * 8)?, set).ok_or("missing lookup table set")?;
    let sampler = find(r.dict(set + 24)?, name).ok_or("missing lookup table")?;
    let absolute = r.u(sampler + 8)? != 0;
    let (size, start) = (r.u(sampler + 12)? as usize, r.ptr(sampler + 16)?);
    require(size % 4 == 0 && size <= 4096, "lookup table size")?;
    let words = (0..size / 4).map(|i| r.u(start + i * 4)).collect::<Result<Vec<_>>>()?;
    registers[pica::REG_TABLE_INDEX] = 0;
    let (mut at, mut entries) = (0, 0);
    // a command is its first value, a header, then any further values, padded to a pair of words
    while at + 1 < words.len() {
        let (first, header) = (words[at], words[at + 1]);
        let further = ((header >> 20) & 0xff) as usize;
        let rest = words.get(at + 2..at + 2 + further).ok_or("truncated lookup table")?;
        for (k, &value) in std::iter::once(&first).chain(rest).enumerate() {
            let register = (header & 0xffff) as usize + if header >> 31 != 0 { k } else { 0 };
            if register == pica::REG_TABLE_INDEX {
                registers[pica::REG_TABLE_INDEX] = value & 0xff;
            } else if (pica::REG_TABLE_DATA..=pica::REG_TABLE_DATA_END).contains(&register) {
                tables.write(registers, value);
                entries += 1;
            }
        }
        at += 2 + further + further % 2;
    }
    require(entries == 256, "incomplete lookup table")?;
    Ok(absolute)
}
