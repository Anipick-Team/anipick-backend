package com.anipick.backend.anime.service;

import com.anipick.backend.anime.domain.*;
import com.anipick.backend.anime.dto.*;
import com.anipick.backend.anime.mapper.AnimeMapper;
import com.anipick.backend.anime.mapper.GenreMapper;
import com.anipick.backend.anime.mapper.StudioMapper;
import com.anipick.backend.anime.util.FormatConvert;
import com.anipick.backend.common.domain.SortOption;
import com.anipick.backend.common.dto.CursorDto;
import com.anipick.backend.common.util.LocalizationUtil;
import com.anipick.backend.image.domain.ImageDefaults;
import com.anipick.backend.ranking.service.RankingService;
import com.anipick.backend.search.dto.StudioItemDto;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class AnimeService {
    private final AnimeMapper mapper;
    private final AnimeCacheService animeCacheService;
    private final GenreMapper genreMapper;
    private final StudioMapper studioMapper;
    private final ObjectMapper objectMapper;
    private final RedisTemplate<String, Object> redisTemplate;
    private final RankingService rankingService;

    @Value("${anime.default-cover-url}")
    private String defaultCoverUrl;

    private static final int ITEM_DEFAULT_SIZE = 10;
    private static final String DAY_WEEK_CURRENT_KEY = "schedule:week:current";

    private static final DateTimeFormatter parser = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy. MM. dd");
    private static final String UNKNOWN_AIR_DATE = "미정";
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    /**
     * 다음 시즌 방영 예정 애니
     */
    public UpcomingSeasonResultDto getUpcomingSeasonAnimes() {
        LocalDate now = LocalDate.now();
        Season nextSeason = Season.getNextSeason(now);
        RangeDate nextSeasonRangDate = SeasonConverter.getNextSeasonRangDate(now);

        String startDate = nextSeasonRangDate.getStartDate();
        String endDate = nextSeasonRangDate.getEndDate();

        int season = nextSeason.getCode();
        String yearSubString = startDate.substring(0, 4);
        int seasonYear = Integer.parseInt(yearSubString);

        RangeDateRequestDto rangeDateRequestDto = RangeDateRequestDto
                .builder()
                .startDate(startDate)
                .endDate(endDate)
                .build();

        List<AnimeAllTitleImgDto> upcomingSeasonAnimes = animeCacheService.getUpcomingSeasonAnimes(rangeDateRequestDto);
        Map<Long, List<String>> genresByAnimeId = getGenresByAnimeId(
                upcomingSeasonAnimes.stream().map(AnimeAllTitleImgDto::getAnimeId).toList()
        );
        List<UpcomingSeasonAnimeItemDto> nextSeasonAnimes = upcomingSeasonAnimes.stream()
                .map(dto -> new UpcomingSeasonAnimeItemDto(
                        dto.getAnimeId(),
                        LocalizationUtil.pickTitle(dto.getTitleMan(), dto.getTitleKor(), dto.getTitleEng(), dto.getTitleRom(), dto.getTitleNat()),
                        dto.getCoverImageUrl(),
                        genresByAnimeId.getOrDefault(dto.getAnimeId(), List.of())
                ))
                .collect(Collectors.toList());

        Collections.shuffle(nextSeasonAnimes);

        if (nextSeasonAnimes.size() > 10) {
            List<UpcomingSeasonAnimeItemDto> animes10SubList = nextSeasonAnimes.subList(0, 10);
            return UpcomingSeasonResultDto.of(season, seasonYear, animes10SubList);
        }
        return UpcomingSeasonResultDto.of(season, seasonYear, nextSeasonAnimes);
    }

    /**
     * 공개예정 애니
     *
     * @param sort      정렬 (latest, popularity, startDate)
     * @param lastId    마지막 ID
     * @param size      개수
     * @param lastValue 정렬이 startDate일 때 문자열 날짜 (ex. "2025-08-09")
     */
    public ComingSoonPageDto getComingSoonAnimes(String sort, Long lastId, Long size, String lastValue) {
        SortOption sortOption = SortOption.of(sort);
        String orderByQuery = sortOption.getOrderByQuery();

        ComingSoonRequestDto comingSoonRequestDto =
                ComingSoonRequestDto.of(lastId, lastValue, size, orderByQuery, defaultCoverUrl);

        long totalCount = mapper.countComingSoon(comingSoonRequestDto);


        switch (sortOption) {
            case LATEST -> {
                return getSortLatestComingSoonAnimes(sort, comingSoonRequestDto, totalCount);
            }
            case POPULARITY -> {
                return getSortPopularityComingSoonAnimes(sort, comingSoonRequestDto, totalCount);
            }
            default -> {
                return getSortStartDateComingSoonAnimes(sort, comingSoonRequestDto, totalCount);
            }
        }
    }

    /**
     * 애니 상세에서 리뷰보기
     *
     * @param animeId   애니 ID
     * @param userId    로그인 중인 유저 ID
     * @param sort      정렬 (latest, likes, ratingDesc, ratingAsc)
     * @param lastId    마지막 ID (최신순일 경우, lastValue는 사용하지 않는다.)
     * @param lastValue 좋아요순일 때(ex. "1234"), 평점순일 때(ex. "4.5")
     * @param size      개수
     */
    public AnimeDetailInfoReviewsPageDto getAnimeInfoReviews(Long animeId, Long userId, String sort, Long lastId, String lastValue, int size) {
        SortOption sortOption = SortOption.of(sort);
        String orderByQuery = sortOption.getOrderByQuery();

        AnimeDetailInfoReviewsRequestDto reviewsRequestDto =
                AnimeDetailInfoReviewsRequestDto.of(animeId, userId, sort, orderByQuery, lastId, lastValue, size);

        long totalCount = mapper.selectAnimeReviewCount(animeId);

        List<AnimeDetailInfoReviewsItemDto> raws = mapper.selectAnimeDetailInfoReviews(reviewsRequestDto);

        List<AnimeDetailInfoReviewsResultDto> convertCreatedAtItems = raws.stream()
                .map(dto -> {
                    LocalDateTime dateTime = LocalDateTime.parse(dto.getCreatedAt(), parser);
                    String formattedDate = dateTime.format(formatter);

                    String imageIdStr = dto.getProfileImageUrl();
                    if (imageIdStr == null) {
                        imageIdStr = "-1";
                    }
                    Long imageId = Long.parseLong(imageIdStr);

                    String imageUrlEndpoint = getImageUrlEndpoint(imageId);

                    return AnimeDetailInfoReviewsResultDto.of(
                            dto.getReviewId(),
                            dto.getUserId(),
                            dto.getNickname(),
                            imageUrlEndpoint,
                            dto.getRating(),
                            dto.getContent(),
                            formattedDate,
                            dto.getIsSpoiler(),
                            dto.getLikeCount(),
                            dto.getIsLiked(),
                            dto.getIsMine()
                    );
                })
                .toList();
        switch (sortOption) {
            // 최신 순
            case LATEST -> {
                return getSortLatestAnimeDetailReviews(totalCount, convertCreatedAtItems, sort);
            }
            // 평점 높은 순
            case RATING_DESC -> {
                return getSortRatingDescAnimeDetailReviews(totalCount, convertCreatedAtItems, sort);
            }
            // 평점 낮은 순
            case RATING_ASC -> {
                return getSortRatingAscAnimeDetailReviews(totalCount, convertCreatedAtItems, sort);
            }
            // 좋아요 순
            default -> {
                return getSortLikesAnimeDetailReviews(totalCount, convertCreatedAtItems, sort);
            }
        }
    }

    /**
     * 애니 상세의 애니 정보
     *
     * @param animeId 애니 ID
     * @param userId  로그인 중인 유저 ID
     */
    public AnimeDetailInfoResultDto getAnimeInfoDetail(Long animeId, Long userId) {
        AnimeDetailInfoItemDto animeDetailInfoItemDto = mapper.selectAnimeInfoDetail(animeId, userId);

        List<String> ottLinkUrls = mapper.selectAnimeOtt(animeId);

        Map<Ott, String> ottLinkByOtt = new EnumMap<>(Ott.class);
        for (String linkUrl : ottLinkUrls) {
            for (Ott ott : Ott.values()) {
                if (linkUrl.contains(ott.getDomain())) {
                    ottLinkByOtt.putIfAbsent(ott, linkUrl);
                    break;
                }
            }
        }

        List<AnimeOtt> otts = Arrays.stream(Ott.values())
                .sorted(Comparator.comparingInt(Ott::getOrder))
                .map(ott -> new AnimeOtt(ott.getDomain(), ottLinkByOtt.get(ott)))
                .toList();


        String airDate;
        AnimeDetailYearSeasonRankingDto yearSeasonRanking;
        if (animeDetailInfoItemDto.getStartDate() == null) {
            airDate = "미정";
            // 방영 미정 애니는 연도-분기 별 랭킹 제외 대상
            yearSeasonRanking = null;
        } else {
            LocalDate startDate = animeDetailInfoItemDto.getStartDate();
            Season season = Season.containsSeason(startDate);
            airDate = animeDetailInfoItemDto.getStartDate().getYear() + "년 " + season.getName();
            yearSeasonRanking = getYearSeasonRanking(animeId, startDate.getYear(), season);
        }

        Long episodeCount;
        if (animeDetailInfoItemDto.getEpisode() == null) {
            episodeCount = 0L;
        } else {
            episodeCount = animeDetailInfoItemDto.getEpisode();
        }

        String type = FormatConvert.toClientType(animeDetailInfoItemDto.getType());

        List<GenreDto> genres = genreMapper.selectGenresByAnimeId(animeId);

        List<StudioItemDto> studios = studioMapper.selectStudiosByAnimeId(animeId)
                .stream()
                .map(StudioItemDto::studioNameTranslationPick)
                .toList();

        String pickTitle = LocalizationUtil.pickTitle(
                animeDetailInfoItemDto.getTitleMan(),
                animeDetailInfoItemDto.getTitleKor(),
                animeDetailInfoItemDto.getTitleEng(),
                animeDetailInfoItemDto.getTitleRom(),
                animeDetailInfoItemDto.getTitleNat()
        );

        String pickDescription = LocalizationUtil.pickDescription(
                animeDetailInfoItemDto.getDescriptionMan(),
                animeDetailInfoItemDto.getDescriptionKor()
        );

        // JVM 기본 타임존과 무관하게 한국 날짜 기준으로 방영 초기 여부를 판정
        LocalDate today = LocalDate.now(SEOUL_ZONE);
        AnimeSocialCountDto socialCount = mapper.selectAnimeSocialCount(animeId);
        AnimeSocialIndicator socialIndicator;
        // 집계 쿼리는 항상 1행이지만, 결과가 없으면 상세 조회를 막지 않고 지표만 미노출
        if (socialCount == null) {
            socialIndicator = AnimeSocialIndicator.hidden();
        } else {
            socialIndicator = AnimeSocialIndicator.of(
                    animeDetailInfoItemDto.getStatus(),
                    animeDetailInfoItemDto.getStartDate(),
                    today,
                    socialCount.getWatchlistCount(),
                    socialCount.getWatchingCount(),
                    socialCount.getFinishedCount()
            );
        }

        return AnimeDetailInfoResultDto.builder()
                .animeId(animeDetailInfoItemDto.getAnimeId())
                .title(pickTitle)
                .coverImageUrl(animeDetailInfoItemDto.getCoverImageUrl())
                .bannerImageUrl(animeDetailInfoItemDto.getBannerImageUrl())
                .description(pickDescription)
                .averageRating(animeDetailInfoItemDto.getAverageRatingAsString())
                .isLiked(animeDetailInfoItemDto.getIsLiked())
                .watchStatus(animeDetailInfoItemDto.getWatchStatus())
                .type(type)
                .reviewCount(animeDetailInfoItemDto.getReviewCount())
                .genres(genres)
                .episode(episodeCount)
                .airDate(airDate)
                .yearSeasonRanking(yearSeasonRanking)
                .status(animeDetailInfoItemDto.getStatus().getStatusName())
                .age(animeDetailInfoItemDto.getAge())
                .studios(studios)
                .airingStatus(animeDetailInfoItemDto.getStatus())
                .socialPhase(socialIndicator.getPhase())
                .metric(socialIndicator.getMetric())
                .count(socialIndicator.getCount())
                .otts(otts)
                .build();
    }

    /**
     * 애니 상세의 연도-분기 별 랭킹 순위
     *
     * @return 랭킹 제외 대상(성인, 장르 없음)이면 null
     */
    private AnimeDetailYearSeasonRankingDto getYearSeasonRanking(Long animeId, int year, Season season) {
        Long rank = rankingService.getYearSeasonRank(animeId, year, season.getCode());
        if (rank == null) {
            return null;
        }
        return AnimeDetailYearSeasonRankingDto.of(year, season.getCode(), rank);
    }

    /**
     * 애니 상세의 함께 볼만한 작품
     *
     * @param animeId 애니 ID
     */
    public List<AnimeItemDto> getAnimeRecommendation(Long animeId) {
        List<AnimeItemDto> items = mapper.selectAnimeInfoRecommendationsByAnimeId(animeId, ITEM_DEFAULT_SIZE)
                .stream()
                .map(AnimeItemDto::animeTitleTranslationPick)
                .toList();
        return items;
    }

    /**
     * 애니 상세의 시리즈 정보
     *
     * @param animeId 애니 ID
     */
    public List<AnimeSeriesItemResultDto> getAnimeSeries(Long animeId) {
        List<AnimeDateItemDto> animeDateItemDtos = mapper.selectAnimeInfoSeriesByAnimeId(animeId, ITEM_DEFAULT_SIZE)
                .stream()
                .map(AnimeDateItemDto::animeTitleTranslationPick)
                .toList();

        List<AnimeSeriesItemResultDto> airDateConvertItems = animeDateItemDtos.stream()
                .map(dto -> {
                    String resultAirDate;
                    LocalDate date = dto.getStartDate();

                    if (date != null) {
                        Season season = Season.containsSeason(date);
                        String seasonName = season.getName();
                        resultAirDate = date.getYear() + "년 " + seasonName;
                    } else {
                        resultAirDate = UNKNOWN_AIR_DATE;
                    }

                    return AnimeSeriesItemResultDto.of(
                            dto.getAnimeId(),
                            dto.getTitle(),
                            dto.getCoverImageUrl(),
                            resultAirDate
                    );
                })
                .toList();
        return airDateConvertItems;
    }

    /**
     * 애니 상세의 캐릭터와 성우진
     *
     * @param animeId 애니 ID
     */
    public List<AnimeCharacterActorItemPickNameDto> getAnimeInfoCharacterActor(Long animeId) {
        List<AnimeCharacterActorItemPickNameDto> items = mapper.selectAnimeInfoCharacterActors(animeId, ITEM_DEFAULT_SIZE)
                .stream()
                .map(item -> {
                    String localizedCharacterName = LocalizationUtil.pickCharacterName(
                            item.getCharacter().getNameKor(),
                            item.getCharacter().getNameEng()
                    );

                    VoiceActorDto voiceActor = item.getVoiceActor();
                    // 캐릭터만 있고, 성우만 존재하는 경우
                    if (voiceActor == null) {
                        return AnimeCharacterActorItemPickNameDto.of(
                                CharacterPickNameDto.from(
                                        item.getCharacter().getId(),
                                        localizedCharacterName,
                                        item.getCharacter().getImageUrl()
                                ),
                                VoiceActorPickNameDto.from(
                                        null,
                                        null,
                                        null
                                )
                        );
                    }

                    String localizedVoiceActorName = LocalizationUtil.pickVoiceActorName(
                            voiceActor.getNameKor(),
                            voiceActor.getNameEng()
                    );

                    return AnimeCharacterActorItemPickNameDto.of(
                            CharacterPickNameDto.from(
                                    item.getCharacter().getId(),
                                    localizedCharacterName,
                                    item.getCharacter().getImageUrl()
                            ),
                            VoiceActorPickNameDto.from(
                                    item.getVoiceActor().getId(),
                                    localizedVoiceActorName,
                                    item.getVoiceActor().getImageUrl()
                            )
                    );
                })
                .toList();
        return items;
    }

    /**
     * 해당 애니의 캐릭터와 성우진 리스트 상세
     *
     * @param animeId   애니 ID
     * @param lastId    마지막 ID (캐릭터 ID)
     * @param lastValue 캐릭터의 역할 (MAIN, SUPPORTING, BACKGROUND)
     * @param size      개수
     */
    public AnimeCharacterActorPageDto getAnimeCharacterActor(Long animeId, Long lastId, AnimeCharacterRole lastValue, int size) {
        List<AnimeCharacterActorResultDto> items = mapper.selectAnimeCharacterActors(animeId, lastId, lastValue, size);

        List<AnimeCharacterActorItemWithRoleDto> pickNameCharacterAndActors = items.stream()
                .map(dto -> {
                            // 캐릭터만 있고, 성우만 존재하는 경우
                            if (dto.getVoiceActor() == null) {
                                return AnimeCharacterActorItemWithRoleDto.of(
                                        CharacterPickNameDto.from(
                                                dto.getCharacter().getId(),
                                                LocalizationUtil.pickCharacterName(dto.getCharacter().getNameKor(),
                                                        dto.getCharacter().getNameEng()),
                                                dto.getCharacter().getImageUrl()
                                        ),
                                        VoiceActorPickNameDto.from(
                                                null,
                                                null,
                                                null
                                        ),
                                        dto.getRole()
                                );
                            }
                            return AnimeCharacterActorItemWithRoleDto.of(
                                    CharacterPickNameDto.from(
                                            dto.getCharacter().getId(),
                                            LocalizationUtil.pickCharacterName(dto.getCharacter().getNameKor(),
                                                    dto.getCharacter().getNameEng()),
                                            dto.getCharacter().getImageUrl()
                                    ),
                                    VoiceActorPickNameDto.from(
                                            dto.getVoiceActor().getId(),
                                            LocalizationUtil.pickVoiceActorName(dto.getVoiceActor().getNameKor(),
                                                    dto.getVoiceActor().getNameEng()),
                                            dto.getVoiceActor().getImageUrl()
                                    ),
                                    dto.getRole()
                            );
                        }
                )
                .toList();

        Long nextId;
        AnimeCharacterRole nextValue;

        if (pickNameCharacterAndActors.isEmpty()) {
            nextId = null;
            nextValue = null;
        } else {
            nextId = pickNameCharacterAndActors.getLast().getCharacter().getId();
            nextValue = pickNameCharacterAndActors.getLast().getRole();
        }

        String nextValueStr;
        if (nextValue == null) {
            nextValueStr = null;
        } else {
            nextValueStr = nextValue.toString();
        }

        CursorDto cursor = CursorDto.of(null, nextId, nextValueStr);
        return AnimeCharacterActorPageDto.of(cursor, pickNameCharacterAndActors);
    }

    /**
     * 해당 애니의 함께 볼만한 작품 리스트 상세
     *
     * @param animeId 애니 ID
     * @param lastId  마지막 ID (애니 ID)
     * @param size    개수
     */
    public AnimeRecommendationPageDto getRecommendationsByAnime(Long animeId, Long lastId, int size) {
        Anime anime = mapper.selectAnimeByAnimeId(animeId);

        String animeTitle = anime.getTitlePick();

        List<AnimeItemDto> items = mapper.selectRecommendationsByAnimeId(animeId, lastId, size)
                .stream()
                .map(AnimeItemDto::animeTitleTranslationPick)
                .toList();

        Long nextId;
        if (items.isEmpty()) {
            nextId = null;
        } else {
            nextId = items.getLast().getAnimeId();
        }
        CursorDto cursor = CursorDto.of(nextId);
        return AnimeRecommendationPageDto.of(animeTitle, cursor, items);
    }

    /**
     * 해당 애니의 시리즈 리스트 상세
     *
     * @param animeId 애니 ID
     * @param lastId  마지막 ID (애니 ID)
     * @param size    개수
     */
    public AnimeSeriesPageDto getSeriesByAnime(Long animeId, Long lastId, int size) {
        long totalCount = mapper.countSeriesAnime(animeId);

        List<AnimeDateItemDto> items = mapper.selectSeriesByAnimeId(animeId, lastId, size)
                .stream()
                .map(AnimeDateItemDto::animeTitleTranslationPick)
                .toList();
        List<AnimeSeriesItemResultDto> airDateConvertItems = items.stream()
                .map(dto -> {
                    String resultAirDate;
                    LocalDate date = dto.getStartDate();

                    if (date != null) {
                        Season season = Season.containsSeason(date);
                        String seasonName = season.getName();
                        resultAirDate = date.getYear() + "년 " + seasonName;
                    } else {
                        resultAirDate = UNKNOWN_AIR_DATE;
                    }

                    return AnimeSeriesItemResultDto.of(
                            dto.getAnimeId(),
                            dto.getTitle(),
                            dto.getCoverImageUrl(),
                            resultAirDate
                    );
                })
                .toList();

        Long nextId;
        if (items.isEmpty()) {
            nextId = null;
        } else {
            nextId = items.getLast().getAnimeId();
        }

        CursorDto cursor = CursorDto.of(nextId);

        return AnimeSeriesPageDto.of(totalCount, cursor, airDateConvertItems);
    }

    /**
     * 요일 별 애니 리스트
     * 기본 정렬은 popularity (인기순)
     * @param day 요일
     * @param sort POPULARITY, LATEST
     * @param lastId 마지막 animeId
     * @param size 리턴 요소 개수
     */
    public AnimeDayOfTheWeekPageDto getDayOfTheWeekAnimes(Day day, String sort, Long lastId, Long size) {
        SortOption sortOption = SortOption.of(sort);

        String jsonString = (String) redisTemplate.opsForHash().get(DAY_WEEK_CURRENT_KEY, day.name());

        log.debug("[요일별 애니] Redis 조회 결과 - key={}, day={}, sort={}, lastId={}, size={}, isNull={}, isBlank={}, jsonLength={}",
                DAY_WEEK_CURRENT_KEY, day.name(), sort, lastId, size, jsonString == null,
                !StringUtils.hasText(jsonString), jsonString == null ? null : jsonString.length());

        if (!StringUtils.hasText(jsonString)) {
            log.warn("[요일별 애니] Redis 데이터 없음 - key={}, day={}", DAY_WEEK_CURRENT_KEY, day.name());
            return AnimeDayOfTheWeekPageDto.empty();
        }
        List<AnimeWeekScheduleDto> animeWeekScheduleDtos;

        try {
            animeWeekScheduleDtos = objectMapper.readValue(jsonString, new TypeReference<List<AnimeWeekScheduleDto>>() {});
        } catch (Exception e) {
            log.error("[요일별 애니] JSON 파싱 실패 - key={}, day={}, jsonLength={}",
                    DAY_WEEK_CURRENT_KEY, day.name(), jsonString.length(), e);
            return AnimeDayOfTheWeekPageDto.empty();
        }

        if (animeWeekScheduleDtos.isEmpty()) {
            return AnimeDayOfTheWeekPageDto.empty();
        }

        // animeWeekScheduleDtos에서 성인 애니 제외한 anime id들을 가져오기
        List<Long> animeIds = animeWeekScheduleDtos.stream()
                .map(AnimeWeekScheduleDto::getAnimeId)
                .toList();

        Map<Long, AnimeAllTitleImgDto> map = mapper.selectNotAdultInAnimeIds(animeIds).stream()
                .collect(Collectors.toMap(
                        AnimeAllTitleImgDto::getAnimeId,
                        item -> item
                ));

        List<AnimeWeekScheduleDto> sortedSchedules;

        // 기본값은 인기순이기에 default 로 설정
        switch (sortOption) {
            case LATEST -> sortedSchedules = animeWeekScheduleDtos.stream()
                                                    .filter(item -> map.containsKey(item.getAnimeId()))
                                                    .sorted(Comparator.comparing(AnimeWeekScheduleDto::getLatestRank))
                                                    .toList();
            default -> sortedSchedules = animeWeekScheduleDtos.stream()
                                                    .filter(item -> map.containsKey(item.getAnimeId()))
                                                    .sorted(Comparator.comparing(AnimeWeekScheduleDto::getPopularityRank))
                                                    .toList();
        }

        Map<Long, List<String>> genresByAnimeId = getGenresByAnimeId(
                sortedSchedules.stream().map(AnimeWeekScheduleDto::getAnimeId).toList()
        );
        List<DayOfWeekAnimeItemDto> sortedResults = new ArrayList<>();

        for (AnimeWeekScheduleDto schedule : sortedSchedules) {
            Long animeId = schedule.getAnimeId();
            AnimeAllTitleImgDto animeAllTitleImgDto = map.get(animeId);

            DayOfWeekAnimeItemDto result = new DayOfWeekAnimeItemDto(
                    animeId,
                    LocalizationUtil.pickTitle(
                            animeAllTitleImgDto.getTitleMan(),
                            animeAllTitleImgDto.getTitleKor(),
                            animeAllTitleImgDto.getTitleEng(),
                            animeAllTitleImgDto.getTitleRom(),
                            animeAllTitleImgDto.getTitleNat()
                    ),
                    animeAllTitleImgDto.getCoverImageUrl(),
                    genresByAnimeId.getOrDefault(animeId, List.of()),
                    animeAllTitleImgDto.getNextEpisode()
            );
            sortedResults.add(result);
        }

        int index = getIndex(sortedResults, lastId);

        List<DayOfWeekAnimeItemDto> result = new ArrayList<>();

        int end = (int) Math.min(index + size, sortedResults.size());

        for (int i = index; i < end; i++) {
            result.add(sortedResults.get(i));
        }

        CursorDto cursorDto;

        if (result.isEmpty()) {
            cursorDto = CursorDto.of(sort, null);
        } else {
            cursorDto = CursorDto.of(sort, result.getLast().getAnimeId());
        }

        log.debug("[요일별 애니] 응답 생성 - day={}, totalCount={}, resultSize={}, lastId={}, size={}",
                day.name(), sortedResults.size(), result.size(), lastId, size);

        return new AnimeDayOfTheWeekPageDto((long) sortedResults.size(), cursorDto, result);
    }

    /**
     * 해당 애니의 내 리뷰 보기
     *
     * @param animeId 애니 ID
     * @param userId  로그인 중인 유저 ID
     */
    public AnimeMyReviewResultDto getAnimeMyReview(Long animeId, Long userId) {
        AnimeMyReviewResultDto result = mapper.selectAnimeMyReview(animeId, userId);

        // 평가를 아예 진행하지 않은 경우
        if (result == null) {
            return AnimeMyReviewResultDto.empty();
        }

        String reviewCreatedAt = result.getCreatedAt();
        LocalDateTime dateTime = LocalDateTime.parse(reviewCreatedAt, parser);

        String formattedDate = dateTime.format(formatter);

        // 평가만 진행한 경우
        if (result.getContent() == null) {
            return AnimeMyReviewResultDto.createdAtOnlyRatingFormatted(result, formattedDate);
        }
        return AnimeMyReviewResultDto.createdAtFormatted(result, formattedDate);
    }

    /**
     * 공개예정 애니의 정렬이 최신순
     *
     * @param sort                 latest
     * @param comingSoonRequestDto
     * @param totalCount
     */
    private ComingSoonPageDto getSortLatestComingSoonAnimes(String sort, ComingSoonRequestDto comingSoonRequestDto, long totalCount) {
        List<ComingSoonItemBasicDto> latestSortAnimes =
                mapper.selectComingSoonLatestAnimes(comingSoonRequestDto).stream()
                        .map(ComingSoonItemBasicDto::animeTitleTranslationPick)
                        .toList();
        Map<Long, List<String>> genresByAnimeId = getGenresByAnimeId(
                latestSortAnimes.stream().map(ComingSoonItemBasicDto::getAnimeId).toList()
        );

        List<ComingSoonItemDto> items = latestSortAnimes.stream()
                .map(b -> new ComingSoonItemDto(
                        b.getAnimeId(),
                        b.getTitle(),
                        b.getCoverImageUrl(),
                        b.getStartDate(),
                        b.getIsAdult(),
                        genresByAnimeId.getOrDefault(b.getAnimeId(), List.of())
                ))
                .collect(Collectors.toList());

        Long nextId;

        if (items.isEmpty()) {
            nextId = null;
        } else {
            nextId = items.getLast().getAnimeId();
        }

        CursorDto cursor = CursorDto.of(sort, nextId, null);
        return ComingSoonPageDto.of(totalCount, cursor, items);
    }

    /**
     * 공개예정 애니의 정렬이 인기순
     *
     * @param sort                 popularity
     * @param comingSoonRequestDto
     * @param totalCount
     */
    private ComingSoonPageDto getSortPopularityComingSoonAnimes(String sort, ComingSoonRequestDto comingSoonRequestDto, long totalCount) {
        List<ComingSoonItemPopularityDto> popularitySortAnimes =
                mapper.selectComingSoonPopularityAnimes(comingSoonRequestDto)
                        .stream()
                        .map(ComingSoonItemPopularityDto::animeTitleTranslationPick)
                        .toList();
        Map<Long, List<String>> genresByAnimeId = getGenresByAnimeId(
                popularitySortAnimes.stream().map(ComingSoonItemPopularityDto::getAnimeId).toList()
        );

        Long nextId;

        if (popularitySortAnimes.isEmpty()) {
            nextId = null;
        } else {
            nextId = popularitySortAnimes.getLast().getScore();
        }

        List<ComingSoonItemDto> items = popularitySortAnimes.stream()
                .map(b -> new ComingSoonItemDto(
                        b.getAnimeId(),
                        b.getTitle(),
                        b.getCoverImageUrl(),
                        b.getStartDate(),
                        b.getIsAdult(),
                        genresByAnimeId.getOrDefault(b.getAnimeId(), List.of())
                ))
                .collect(Collectors.toList());

        CursorDto cursor = CursorDto.of(sort, nextId, null);
        return ComingSoonPageDto.of(totalCount, cursor, items);
    }

    /**
     * 공개예정 애니의 정렬이 방영 예정 순
     *
     * @param sort                 startDate
     * @param comingSoonRequestDto
     * @param totalCount
     */
    private ComingSoonPageDto getSortStartDateComingSoonAnimes(String sort, ComingSoonRequestDto comingSoonRequestDto, long totalCount) {
        List<ComingSoonItemAllTitleDto> starDateSortAnimes =
                mapper.selectComingSoonStartDateAnimes(comingSoonRequestDto);

        String nextValue;

        if (starDateSortAnimes.isEmpty()) {
            nextValue = null;
        } else {
            nextValue = starDateSortAnimes.getLast().getStartDate();
        }

        List<ComingSoonItemBasicDto> typeCovertAnimes = starDateSortAnimes.stream()
                .map(ComingSoonItemBasicDto::animeTitleTranslationPick)
                .collect(Collectors.toList());
        Map<Long, List<String>> genresByAnimeId = getGenresByAnimeId(
                typeCovertAnimes.stream().map(ComingSoonItemBasicDto::getAnimeId).toList()
        );

        List<ComingSoonItemDto> items = typeCovertAnimes.stream()
                .map(b -> new ComingSoonItemDto(
                        b.getAnimeId(),
                        b.getTitle(),
                        b.getCoverImageUrl(),
                        b.getStartDate(),
                        b.getIsAdult(),
                        genresByAnimeId.getOrDefault(b.getAnimeId(), List.of())
                ))
                .collect(Collectors.toList());

        Long nextId;

        if (starDateSortAnimes.isEmpty()) {
            nextId = null;
        } else {
            nextId = starDateSortAnimes.getLast().getAnimeId();
        }
        CursorDto cursor = CursorDto.of(sort, nextId, nextValue);
        return ComingSoonPageDto.of(totalCount, cursor, items);
    }

    /**
     * 애니 상세에서 리뷰보기의 최신순
     *
     * @param totalCount
     * @param items
     * @param sort       latest
     */
    private AnimeDetailInfoReviewsPageDto getSortLatestAnimeDetailReviews(long totalCount, List<AnimeDetailInfoReviewsResultDto> items, String sort) {
        Long nextId;

        if (items.isEmpty()) {
            nextId = null;
        } else {
            nextId = items.getLast().getReviewId();
        }

        CursorDto cursor = CursorDto.of(sort, nextId);

        return AnimeDetailInfoReviewsPageDto.of(totalCount, cursor, items);
    }

    /**
     * 애니 상세에서 리뷰보기의 평점 높은 순
     *
     * @param totalCount
     * @param items
     * @param sort       ratingDesc
     */
    private AnimeDetailInfoReviewsPageDto getSortRatingDescAnimeDetailReviews(long totalCount, List<AnimeDetailInfoReviewsResultDto> items, String sort) {
        Long nextId;
        Double nextValue;

        if (items.isEmpty()) {
            nextId = null;
            nextValue = null;
        } else {
            nextId = items.getLast().getReviewId();
            nextValue = items.getLast().getRating();
        }

        String nextValueStr;
        if (nextValue == null) {
            nextValueStr = null;
        } else {
            nextValueStr = nextValue.toString();
        }

        CursorDto cursor = CursorDto.of(sort, nextId, nextValueStr);

        return AnimeDetailInfoReviewsPageDto.of(totalCount, cursor, items);
    }

    /**
     * 애니 상세에서 리뷰보기의 평점 낮은 순
     *
     * @param totalCount
     * @param items
     * @param sort       ratingAsc
     */
    private AnimeDetailInfoReviewsPageDto getSortRatingAscAnimeDetailReviews(long totalCount, List<AnimeDetailInfoReviewsResultDto> items, String sort) {
        Long nextId;
        Double nextValue;

        if (items.isEmpty()) {
            nextId = null;
            nextValue = null;
        } else {
            nextId = items.getLast().getReviewId();
            nextValue = items.getLast().getRating();
        }

        String nextValueStr;
        if (nextValue == null) {
            nextValueStr = null;
        } else {
            nextValueStr = nextValue.toString();
        }

        CursorDto cursor = CursorDto.of(sort, nextId, nextValueStr);

        return AnimeDetailInfoReviewsPageDto.of(totalCount, cursor, items);
    }

    /**
     * 애니 상세에서 리뷰보기의 좋아요 순
     *
     * @param totalCount
     * @param items
     * @param sort       likes
     */
    private AnimeDetailInfoReviewsPageDto getSortLikesAnimeDetailReviews(long totalCount, List<AnimeDetailInfoReviewsResultDto> items, String sort) {
        Long nextId;
        Long nextValue;

        if (items.isEmpty()) {
            nextId = null;
            nextValue = null;
        } else {
            nextId = items.getLast().getReviewId();
            nextValue = items.getLast().getLikeCount();
        }

        String nextValueStr;
        if (nextValue == null) {
            nextValueStr = null;
        } else {
            nextValueStr = nextValue.toString();
        }

        CursorDto cursor = CursorDto.of(sort, nextId, nextValueStr);

        return AnimeDetailInfoReviewsPageDto.of(totalCount, cursor, items);
    }

    private Map<Long, List<String>> getGenresByAnimeId(List<Long> animeIds) {
        if (animeIds.isEmpty()) {
            return Map.of();
        }

        return genreMapper.selectGenresByAnimeIds(animeIds).stream()
                .collect(Collectors.groupingBy(
                        AnimeGenreDto::getAnimeId,
                        Collectors.mapping(AnimeGenreDto::getGenreName, Collectors.toList())
                ));
    }

    /**
     * 유저의 프로필 사진 URL 생성
     *
     * @param imageId 유저 ID (auth_id)
     */
    private String getImageUrlEndpoint(Long imageId) {
        return ImageDefaults.IMAGE_ENDPOINT + imageId;
    }

    /**
     * 인덱스 찾기
     *
     */
    private static int getIndex(List<DayOfWeekAnimeItemDto> dtos, Long lastId) {
        int index = 0;
        if (lastId == null) {
            return index;
        }
        for (int i = 0; i < dtos.size(); i++) {
            Long animeId = dtos.get(i).getAnimeId();
            if (lastId.equals(animeId)) {
                return i + 1;
            }
        }
        return index;
    }
}