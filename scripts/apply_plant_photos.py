# -*- coding: utf-8 -*-
"""Проставляет photo/credit каждой позиции болезней и вредителей во всех JSON библиотеки и обновляет CREDITS.md.

Все 220 культур × болезни/вредители (1493 позиции; исторически скрипт создавался для 118/834 и маппит фото по типу) покрыты фото по каноническим типам (60 типов, 58 файлов):
фото типа переиспользуется для родственных болезней/вредителей разных культур. Если добавить новую болезнь/вредителя
с неизвестным названием, скрипт сообщит о непокрытых позициях (и тест test_every_disease_and_pest_has_photo упадёт) —
добавьте ключевое слово в classify-функцию или новый тип.

Запуск из корня проекта:  .venv\Scripts\python.exe scripts\apply_plant_photos.py
"""
from __future__ import annotations

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PLANTS = ROOT / "backend" / "app" / "data" / "plants"
DEST = ROOT / "frontend" / "img" / "diseases"

# файл -> {title, author, license, source, credit}
PHOTO_TABLE = {
    "ant.jpg": {
        "title": "Муравьи",
        "credit": "Фото: Joss Carr, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Joss Carr",
        "source": "https://www.inaturalist.org/observations/391342598"
    },
    "anthracnose.jpg": {
        "title": "Антракноз",
        "credit": "Фото: Alan Rockefeller, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Alan Rockefeller",
        "source": "https://www.inaturalist.org/observations/111610160"
    },
    "apple_aphid.jpg": {
        "title": "Тля (яблоня)",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/167325682"
    },
    "apple_codling_moth.jpg": {
        "title": "Плодожорка (имаго)",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/296185431"
    },
    "apple_powdery_mildew.jpg": {
        "title": "Мучнистая роса (яблоня)",
        "credit": "Фото: Jose Gutierrez Higa, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "",
        "source": "https://www.inaturalist.org/observations/356977966"
    },
    "apple_scab.jpg": {
        "title": "Парша (яблоня)",
        "credit": "Фото: Jennifer Arrow, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "",
        "source": "https://www.inaturalist.org/observations/250317416"
    },
    "bacterial_canker.jpg": {
        "title": "Бактериальный рак (Agrobacterium tumefaciens)",
        "credit": "Фото: Dr. Nasser Halaweh, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Dr. Nasser Halaweh",
        "source": "https://www.inaturalist.org/observations/29156801"
    },
    "bark_beetle.jpg": {
        "title": "Короеды и заболонники",
        "credit": "Фото: agujaceratops, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "agujaceratops",
        "source": "https://www.inaturalist.org/observations/38298549"
    },
    "bird.jpg": {
        "title": "Птицы",
        "credit": "Фото: egorbirder, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "egorbirder",
        "source": "https://www.inaturalist.org/observations/72752929"
    },
    "black_leg.jpg": {
        "title": "Чёрная ножка рассады",
        "credit": "Фото: Eugene Popov, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Eugene Popov",
        "source": "https://www.inaturalist.org/observations/124523683"
    },
    "black_scurf.jpg": {
        "title": "Ризоктониоз (чёрная парша)",
        "credit": "Фото: Matt Bowser, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Matt Bowser",
        "source": "https://www.inaturalist.org/observations/4753911"
    },
    "branch_canker.jpg": {
        "title": "Некроз коры и усыхание побегов (Cytospora / Phomopsis)",
        "credit": "Фото: Justin Paulin, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Justin Paulin",
        "source": "https://www.inaturalist.org/observations/259568002"
    },
    "bronze_beetle.jpg": {
        "title": "Бронзовка",
        "credit": "Фото: Tiago Carrapiço, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Tiago Carrapiço",
        "source": "https://www.inaturalist.org/observations/418926731"
    },
    "cabbage_white.jpg": {
        "title": "Капустная белянка",
        "credit": "Фото: Corey Farwell, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Corey Farwell",
        "source": "https://www.inaturalist.org/observations/174801633"
    },
    "chlorosis.jpg": {
        "title": "Хлороз (желтизна листьев)",
        "credit": "Фото: Senna Bryce Robeson, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Senna Bryce Robeson",
        "source": "https://www.inaturalist.org/observations/316680789"
    },
    "clubroot.jpg": {
        "title": "Кила (Plasmodiophora brassicae)",
        "credit": "Фото: Ben Hayden, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Ben Hayden",
        "source": "https://www.inaturalist.org/observations/4438482"
    },
    "conifer_blight.jpg": {
        "title": "Бурое шютте хвойных (Lophodermium / Didymascella)",
        "credit": "Фото: Justin Paulin, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Justin Paulin",
        "source": "https://www.inaturalist.org/observations/162264377"
    },
    "cutworm.jpg": {
        "title": "Совки (гусеницы)",
        "credit": "Фото: SteveM4560, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "SteveM4560",
        "source": "https://www.inaturalist.org/observations/281456259"
    },
    "fire_blight.jpg": {
        "title": "Бактериальный ожог (Erwinia amylovora)",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/68020553"
    },
    "flea_beetle.jpg": {
        "title": "Крестоцветные блошки",
        "credit": "Фото: Grey Smith, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Grey Smith",
        "source": "https://www.inaturalist.org/observations/93334008"
    },
    "fly.jpg": {
        "title": "Мухи (луковая, капустная, морковная, вишнёвая)",
        "credit": "Фото: Mike Kerry, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Mike Kerry",
        "source": "https://www.inaturalist.org/observations/34062091"
    },
    "grape_mildew.jpg": {
        "title": "Ложная мучнистая роса / милдью (виноград)",
        "credit": "Фото: Crap Fou, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "",
        "source": "https://www.inaturalist.org/observations/232535887"
    },
    "gray_mold.jpg": {
        "title": "Серая гниль (Botrytis cinerea)",
        "credit": "Фото: Alex Press, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Alex Press",
        "source": "https://www.inaturalist.org/observations/322464815"
    },
    "hawthorn_butterfly.jpg": {
        "title": "Боярышница",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/287389744"
    },
    "leaf_beetle.jpg": {
        "title": "Листоеды и трещалки",
        "credit": "Фото: eml23, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "eml23",
        "source": "https://www.inaturalist.org/observations/279576442"
    },
    "leaf_spot.jpg": {
        "title": "Пятнистость листьев",
        "credit": "Фото: Stephen Thorpe, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Stephen Thorpe",
        "source": "https://www.inaturalist.org/observations/133561631"
    },
    "leafhopper.jpg": {
        "title": "Цикадки",
        "credit": "Фото: Jerry Lanfear, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Jerry Lanfear",
        "source": "https://www.inaturalist.org/observations/16764544"
    },
    "leafroller.jpg": {
        "title": "Листовёртки",
        "credit": "Фото: William Harland, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "William Harland",
        "source": "https://www.inaturalist.org/observations/358201503"
    },
    "mole_cricket.jpg": {
        "title": "Медведка",
        "credit": "Фото: dhfischer, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "dhfischer",
        "source": "https://www.inaturalist.org/observations/68610447"
    },
    "moniliosis.jpg": {
        "title": "Монилиоз / плодовая гниль (Monilinia)",
        "credit": "Фото: Mikko Heikkinen, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Mikko Heikkinen",
        "source": "https://www.inaturalist.org/observations/58403645"
    },
    "mosaic.jpg": {
        "title": "Вирусная мозаика и пестролепестность: белые штрихи на лепестках",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/358135638"
    },
    "moth.jpg": {
        "title": "Моли, огнёвки, пяденицы",
        "credit": "Фото: Aalbert Rebergen, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Aalbert Rebergen",
        "source": "https://www.inaturalist.org/observations/70126354"
    },
    "nematode.jpg": {
        "title": "Нематоды",
        "credit": "Фото: Ramsey Sullivan, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Ramsey Sullivan",
        "source": "https://www.inaturalist.org/observations/279218455"
    },
    "peach_curl.jpg": {
        "title": "Курчавость листьев (Taphrina deformans)",
        "credit": "Фото: Peter Chen 2.0, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Peter Chen 2.0",
        "source": "https://www.inaturalist.org/observations/153938910"
    },
    "pear_rust.jpg": {
        "title": "Ржавчина (груша)",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/257279698"
    },
    "phylloxera.jpg": {
        "title": "Филлоксера",
        "credit": "Фото: harrier, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "harrier",
        "source": "https://www.inaturalist.org/observations/267139142"
    },
    "plum_pocket.jpg": {
        "title": "Кармашки сливы (Taphrina pruni)",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/358585734"
    },
    "potato_colorado_beetle.jpg": {
        "title": "Колорадский жук",
        "credit": "Фото: Barry Cottam, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "",
        "source": "https://www.inaturalist.org/observations/141207225"
    },
    "psyllid.jpg": {
        "title": "Медяницы и листоблошки",
        "credit": "Фото: Mark Richman, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Mark Richman",
        "source": "https://www.inaturalist.org/observations/169042660"
    },
    "rodent.jpg": {
        "title": "Мышевидные грызуны",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/129422513"
    },
    "root_rot.jpg": {
        "title": "Корневая гниль",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/111986984"
    },
    "rose_black_spot.jpg": {
        "title": "Чёрная пятнистость (роза)",
        "credit": "Фото: reagan peschke, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "",
        "source": "https://www.inaturalist.org/observations/217385405"
    },
    "sawfly.jpg": {
        "title": "Пилильщики",
        "credit": "Фото: Jaro Guzinski, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Jaro Guzinski",
        "source": "https://www.inaturalist.org/observations/36839047"
    },
    "scale.jpg": {
        "title": "Щитовки",
        "credit": "Фото: Alison Northup, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Alison Northup",
        "source": "https://www.inaturalist.org/observations/8202727"
    },
    "shield_bug.jpg": {
        "title": "Клопы-щитники",
        "credit": "Фото: Marcel_Pepin, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Marcel_Pepin",
        "source": "https://www.inaturalist.org/observations/314253397"
    },
    "slug.jpg": {
        "title": "Слизни",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/202842453"
    },
    "smut.jpg": {
        "title": "Головня (Ustilago maydis)",
        "credit": "Фото: Kevin Faccenda, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Kevin Faccenda",
        "source": "https://www.inaturalist.org/observations/236408479"
    },
    "soft_rot.jpg": {
        "title": "Мягкая бактериальная гниль (Pectobacterium)",
        "credit": "Фото: the swamp ass, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "the swamp ass",
        "source": "https://www.inaturalist.org/observations/47325607"
    },
    "spider_mite.jpg": {
        "title": "Паутинный клещ (Tetranychus urticae)",
        "credit": "Фото: Wynand Uys, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Wynand Uys",
        "source": "https://www.inaturalist.org/observations/320606408"
    },
    "spittlebug.jpg": {
        "title": "Пенница-слюнявка",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/361956892"
    },
    "thrips.jpg": {
        "title": "Трипсы",
        "credit": "Фото: Julia Palmer, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Julia Palmer",
        "source": "https://www.inaturalist.org/observations/302689373"
    },
    "tomato_late_blight.jpg": {
        "title": "Фитофтороз (томат)",
        "credit": "Фото: kitbeard, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "",
        "source": "https://www.inaturalist.org/observations/59113893"
    },
    "wasp.jpg": {
        "title": "Осы",
        "credit": "Фото: Clive Freedman, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Clive Freedman",
        "source": "https://www.inaturalist.org/observations/132842991"
    },
    "weevil.jpg": {
        "title": "Долгоносики и цветоеды",
        "credit": "Фото: Stephen Thorpe, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Stephen Thorpe",
        "source": "https://www.inaturalist.org/observations/237414880"
    },
    "white_rot.jpg": {
        "title": "Белая гниль (Sclerotinia sclerotiorum)",
        "credit": "Фото: Jie-Hao Ou, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Jie-Hao Ou",
        "source": "https://www.inaturalist.org/observations/103472629"
    },
    "whitefly.jpg": {
        "title": "Белокрылка",
        "credit": "Фото: Mike Bowie, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Mike Bowie",
        "source": "https://www.inaturalist.org/observations/35973145"
    },
    "wilt.jpg": {
        "title": "Сосудистые увядания (вертициллёз, фузариоз): пожелтение и некроз листьев",
        "credit": "Фото: iNaturalist, CC0",
        "license": "CC0",
        "author": "",
        "source": "https://www.inaturalist.org/observations/57969425"
    },
    "wireworm.jpg": {
        "title": "Проволочники (жуки-щелкуны)",
        "credit": "Фото: Alexis Tinker-Tsavalas, iNaturalist, CC BY",
        "license": "CC BY",
        "author": "Alexis Tinker-Tsavalas",
        "source": "https://www.inaturalist.org/observations/25792737"
    }
}

# тип -> файл фото в frontend/img/diseases
TYPE_FILE = {
    "gray_mold": "gray_mold.jpg",
    "root_rot": "root_rot.jpg",
    "black_leg": "black_leg.jpg",
    "fusarium_wilt": "wilt.jpg",
    "wilt": "wilt.jpg",
    "leaf_spot": "leaf_spot.jpg",
    "anthracnose": "anthracnose.jpg",
    "fire_blight": "fire_blight.jpg",
    "clubroot": "clubroot.jpg",
    "white_rot": "white_rot.jpg",
    "moniliosis": "moniliosis.jpg",
    "black_scurf": "black_scurf.jpg",
    "smut": "smut.jpg",
    "peach_curl": "peach_curl.jpg",
    "plum_pocket": "plum_pocket.jpg",
    "tulip_breaking": "mosaic.jpg",
    "mosaic": "mosaic.jpg",
    "chlorosis": "chlorosis.jpg",
    "bacterial_canker": "bacterial_canker.jpg",
    "soft_rot": "soft_rot.jpg",
    "branch_canker": "branch_canker.jpg",
    "conifer_blight": "conifer_blight.jpg",
    "spider_mite": "spider_mite.jpg",
    "slug": "slug.jpg",
    "thrips": "thrips.jpg",
    "leafroller": "leafroller.jpg",
    "scale": "scale.jpg",
    "whitefly": "whitefly.jpg",
    "flea_beetle": "flea_beetle.jpg",
    "cutworm": "cutworm.jpg",
    "cabbage_white": "cabbage_white.jpg",
    "hawthorn_butterfly": "hawthorn_butterfly.jpg",
    "moth": "moth.jpg",
    "fly": "fly.jpg",
    "sawfly": "sawfly.jpg",
    "weevil": "weevil.jpg",
    "wireworm": "wireworm.jpg",
    "mole_cricket": "mole_cricket.jpg",
    "ant": "ant.jpg",
    "wasp": "wasp.jpg",
    "bird": "bird.jpg",
    "rodent": "rodent.jpg",
    "nematode": "nematode.jpg",
    "phylloxera": "phylloxera.jpg",
    "spittlebug": "spittlebug.jpg",
    "leafhopper": "leafhopper.jpg",
    "psyllid": "psyllid.jpg",
    "shield_bug": "shield_bug.jpg",
    "bark_beetle": "bark_beetle.jpg",
    "leaf_beetle": "leaf_beetle.jpg",
    "bronze_beetle": "bronze_beetle.jpg",
    "powdery_mildew": "apple_powdery_mildew.jpg",
    "downy_mildew": "grape_mildew.jpg",
    "rust": "pear_rust.jpg",
    "late_blight": "tomato_late_blight.jpg",
    "scab": "apple_scab.jpg",
    "black_spot": "rose_black_spot.jpg",
    "aphid": "apple_aphid.jpg",
    "codling_moth": "apple_codling_moth.jpg",
    "colorado_beetle": "potato_colorado_beetle.jpg"
}


def disease_type(name, pid):
    n = name.lower().replace("ё", "е")
    if "ложн" in n or "пероноспороз" in n or "милдью" in n: return "downy_mildew"
    if "мучнистая роса" in n or "оидиум" in n: return "powdery_mildew"
    if "серая гниль" in n or "шейковая гниль" in n: return "gray_mold"
    if "белая гниль" in n or "склеротиниоз" in n: return "white_rot"
    if "корневая гниль" in n or "корневые гнили" in n or "корнеед" in n or "черная корневая гниль" in n or "корневые и стеблевые гнили" in n:
        return "root_rot"
    if "черная ножка" in n: return "black_leg"
    if "фузариоз" in n: return "fusarium_wilt"
    if "вертицилл" in n or "трахеомикоз" in n or "увядание клематиса" in n or "вилт" in n: return "wilt"
    if "антракноз" in n: return "anthracnose"
    if "ржавчин" in n: return "rust"
    if "фитофтороз" in n: return "late_blight"
    if "кила" in n: return "clubroot"
    if "ризоктониоз" in n or "черная парша" in n: return "black_scurf"
    if "головн" in n: return "smut"
    if "курчавость" in n: return "peach_curl"
    if "кармашки" in n: return "plum_pocket"
    if "пестролепестност" in n: return "tulip_breaking"
    if "мозаика" in n: return "mosaic"
    if "хлороз" in n: return "chlorosis"
    if "парша" in n: return "scab"
    if "черная пятнистость" in n: return "black_spot"
    if "монилиоз" in n or "плодовая гниль" in n or "эндомикоз" in n: return "moniliosis"
    if "ожог" in n or "бактериальный некроз" in n: return "fire_blight"
    if "бактериальный рак" in n: return "bacterial_canker"
    if "слизистый бактериоз" in n: return "soft_rot"
    if "сосудистый бактериоз" in n: return "leaf_spot"
    if "бактериальн" in n and "гниль" in n: return "soft_rot"
    if "бактериальн" in n: return "leaf_spot"
    if "фомопсис" in n or "цитоспороз" in n or "усыхание побегов" in n: return "branch_canker"
    if "шютте" in n: return "conifer_blight"
    if "фомоз" in n: return "root_rot" if pid in ("carrot", "beet") else "leaf_spot"
    keys = ("пятнистост", "септориоз", "альтернариоз", "аскохитоз", "церкоспороз", "коккомикоз",
            "полистигмоз", "гельминтоспориоз", "гетероспориоз", "рамуляриоз", "филлостиктоз",
            "кладоспориоз", "клястероспориоз")
    if any(k in n for k in keys): return "leaf_spot"
    return None

def pest_type(name, pid):
    n = name.lower().replace("ё", "е")
    if "тля" in n: return "aphid"
    if "клещ" in n: return "spider_mite"
    if "слизн" in n: return "slug"
    if "трипс" in n: return "thrips"
    if "листовёрт" in n or "листоверт" in n: return "leafroller"
    if "щитовк" in n: return "scale"
    if "белокрылк" in n: return "whitefly"
    if "блошк" in n: return "flea_beetle"
    if "плодожорк" in n: return "codling_moth"
    if "колорадск" in n: return "colorado_beetle"
    if "белянк" in n: return "cabbage_white"
    if "боярышниц" in n: return "hawthorn_butterfly"
    if "совк" in n or "гусениц" in n: return "cutworm"
    if "моль" in n or "огневк" in n or "пядениц" in n or "стеклянниц" in n or "мотыл" in n: return "moth"
    if "муха" in n or "галлиц" in n or "журчалк" in n: return "fly"
    if "пилильщик" in n: return "sawfly"
    if "долгоносик" in n or "цветоед" in n or "зерновка" in n: return "weevil"
    if "проволочник" in n: return "wireworm"
    if "медведк" in n: return "mole_cricket"
    if "муравь" in n: return "ant"
    if n.strip() == "осы" or n.startswith("осы "): return "wasp"
    if "птиц" in n: return "bird"
    if "грызун" in n: return "rodent"
    if "нематод" in n: return "nematode"
    if "филлоксер" in n: return "phylloxera"
    if "пенниц" in n: return "spittlebug"
    if "цикадк" in n: return "leafhopper"
    if "медяниц" in n or "листоблошк" in n: return "psyllid"
    if "клоп" in n: return "shield_bug"
    if "короед" in n or "заболонник" in n: return "bark_beetle"
    if "листоед" in n or "трещалк" in n or "малинный жук" in n: return "leaf_beetle"
    if "бронзовк" in n: return "bronze_beetle"
    return None



def write_credits() -> None:
    lines = ["# Фото болезней и вредителей", "",
             "Иллюстративные фотографии к болезням и вредителям библиотеки (не диагностика).",
             "Источник — iNaturalist, лицензии CC0 / CC BY / CC BY-SA; файлы уменьшены до 640×480 и обрезаны для карточек.",
             "Одно фото типа используется для родственных болезней/вредителей разных культур (например, «Тля», «Мучнистая роса», «Серая гниль»).", "",
             "| Файл | Что на фото | Автор | Лицензия | Источник |", "|---|---|---|---|---|"]
    for fn in sorted(PHOTO_TABLE):
        p = PHOTO_TABLE[fn]
        lines.append(f"| `{fn}` | {p['title']} | {p.get('author') or 'iNaturalist'} | {p['license']} | {p['source']} |")
    (DEST / "CREDITS.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> None:
    missing: list[tuple[str, str, str, str | None]] = []
    applied = 0
    total = 0
    for f in sorted(PLANTS.glob("*.json")):
        arr = json.loads(f.read_text(encoding="utf-8"))
        changed = False
        for p in arr:
            for kind in ("diseases", "pests"):
                for it in p.get(kind, []):
                    total += 1
                    t = disease_type(it["name"], p["id"]) if kind == "diseases" else pest_type(it["name"], p["id"])
                    fn = TYPE_FILE.get(t) if t else None
                    if not fn or fn not in PHOTO_TABLE or not (DEST / fn).is_file():
                        missing.append((p["id"], kind, it["name"], t))
                        continue
                    it["photo"] = f"img/diseases/{fn}"
                    it["credit"] = PHOTO_TABLE[fn]["credit"]
                    applied += 1
                    changed = True
        if changed:
            f.write_text(json.dumps(arr, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    write_credits()
    print(f"Позиций с фото: {applied}/{total}; файлов фото: {len(PHOTO_TABLE)}")
    if missing:
        for m in missing[:40]:
            print("  НЕТ ФОТО:", m)
        raise SystemExit(f"Не покрыто фото {len(missing)} позиций — добавьте правила/типы.")


if __name__ == "__main__":
    main()
