// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

import java.io.File;
import java.nio.file.Path;
import net.minecraftforge.srgutils.IMappingFile;
import net.minecraftforge.srgutils.IRenamer;

final class ForgeMappings {
    public static void main(String[] args) throws Exception {
        var officialToObfuscated = IMappingFile.load(new File(args[0])).merge(IMappingFile.load(new File(args[1])));
        var obfuscatedToSrg = IMappingFile.load(new File(args[2]));
        // The installer mappings can leave client-only class names obfuscated. Forge only
        // uses SRG member names at runtime, with Mojang class names on both sides.
        officialToObfuscated.chain(obfuscatedToSrg).rename(new IRenamer() {
            @Override
            public String rename(IMappingFile.IClass type) {
                return type.getOriginal();
            }
        }).write(Path.of(args[3]), IMappingFile.Format.TSRG, false);
    }
}
